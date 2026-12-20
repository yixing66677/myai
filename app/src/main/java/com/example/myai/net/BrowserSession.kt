package com.example.myai.net

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 给「模型自己点按钮」用的常驻无界面页面会话。
 *
 * 与 [WebCrawler.fetch] 的区别：fetch 每次调用新建一个 WebView、取完立即 destroy，
 * 因此没有跨调用的页面状态，点完按钮无法在同一页面上继续。
 * 这里保持**一个**常驻 WebView，页面在两次工具调用之间存活：
 *  1. open()   打开页面 → 返回 {title,url,text,actions:[{i,tag,text,href,f}]}
 *  2. click()  按 actions 里的编号 i 真实点击该元素
 *  3. fill()   往编号对应的输入框里填字（先填搜索框再点搜索按钮）
 *  4. scroll() 上/下滑一屏，等懒加载补内容后再读一遍
 * 每一步都返回同一结构，模型可按新编号继续。
 *
 * 编号不写在 DOM 属性里，而是存在页面内的全局注册表 `window.__myaiReg`（id → 元素引用）。
 * 这样同源 iframe 里的元素也能被同一个编号体系覆盖，点击时直接拿到元素，不依赖选择器。
 */
object BrowserSession {

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Safari/537.36"

    private const val TEXT_LIMIT = 12000

    /** 页面稳定等待：onPageFinished 之后再等这么久，避免只拿到骨架。 */
    private const val SETTLE_MS = 1500L

    /** 点击后若没触发页面跳转（前端 SPA/展开更多），也给这么多时间让 DOM 变完。 */
    private const val CLICK_SETTLE_MS = 2000L

    /** 填字后 DOM 响应一般很快，短等即可。 */
    private const val FILL_SETTLE_MS = 500L

    /** 滚屏后要等懒加载补数据。 */
    private const val SCROLL_SETTLE_MS = 1200L

    /** 空闲这么久没有任何操作就销毁 WebView，别一直占着内存（太长白占内存，太短会把长链路点断）。 */
    private const val IDLE_CLOSE_MS = 10 * 60 * 1000L

    private val handler = Handler(Looper.getMainLooper())
    private val settle = Runnable { deliver() }
    private val idleClose = Runnable { close() }

    @Volatile private var wv: WebView? = null
    @Volatile private var current: Op? = null
    private var lastUrl: String = ""

    /**
     * 只有「本次操作自己发起的加载」才允许触发自动抽取。
     * 上一次点击留下的迟到 onPageFinished 若在本次操作中途落地，会把点击前的旧页面当结果返回，必须挡掉。
     */
    @Volatile private var armed = false

    private class Op(val timeoutMs: Long, val fromUrl: String = "", val kind: String = "open") {
        val latch = CountDownLatch(1)
        @Volatile var result: String? = null
        @Volatile var done = false
        /** 额外要并进结果的字段（例如滚屏状态）。 */
        @Volatile var extra: JSONObject? = null
    }

    /**
     * 可点元素清单：主文档 + 同源 iframe（最多两层）里的可见按钮/链接/输入框。
     * 编号写进页面全局注册表，元素被移除后编号会判定失效（isConnected=false）。
     */
    private val ACTIONS_JS = """
JSON.stringify((function(){
var SEL='a[href],button,input,select,textarea,label,[role=button],[role=link],[role=tab],[onclick]';
var reg=window.__myaiReg;
if(!reg){ reg={key:Math.random().toString(36).slice(2,6),n:0,map:{}}; window.__myaiReg=reg; }
var out=[];
function idOf(el){
  var k=null;
  try{ k=el.__myaiId||null; }catch(e){}
  if(k!==null&&reg.map[k]&&reg.map[k].el===el) return k;
  var id=reg.key+'.'+(reg.n++);
  reg.map[id]={el:el};
  try{ el.__myaiId=id; }catch(e){}
  return id;
}
function scan(doc,depth){
  if(!doc||out.length>=60) return;
  var w=doc.defaultView||window;
  var els=[];
  try{ els=[].slice.call(doc.querySelectorAll(SEL)); }catch(e){ return; }
  for(var k=0;k<els.length&&out.length<60;k++){
    var el=els[k],st;
    try{ st=w.getComputedStyle(el); }catch(e){ continue; }
    if(!st||st.display==='none'||st.visibility==='hidden'||st.opacity==='0') continue;
    var r;
    try{ r=el.getBoundingClientRect(); }catch(e){ continue; }
    if(!r||r.width<6||r.height<6) continue;
    var tag=(el.tagName||'').toLowerCase();
    var kind=tag;
    if(tag==='input') kind='input:'+((el.getAttribute('type')||'text').toLowerCase());
    var txt=((el.innerText||el.value||el.getAttribute('aria-label')||el.getAttribute('placeholder')||el.getAttribute('title')||'')+'').replace(/\s+/g,' ').trim().slice(0,60);
    var href=tag==='a'?(el.href||''):'';
    if(!txt&&!href&&kind.indexOf('input')<0&&tag!=='select'&&tag!=='textarea') continue;
    out.push({i:idOf(el),tag:kind,text:txt,href:href,f:depth});
  }
  if(depth>=2) return;
  var frames=[];
  try{ frames=[].slice.call(doc.querySelectorAll('iframe,frame')); }catch(e){ return; }
  for(var j=0;j<frames.length&&out.length<60;j++){
    var d=null;
    try{ d=frames[j].contentDocument; }catch(e){ d=null; }
    if(d&&d.body) scan(d,depth+1);
  }
}
scan(document,0);
return {actions:out};
})())
"""

    /** 按编号取元素：注册表里拿引用，元素已被移除（或编号来自上一页）就判 MISS，避免点错节点。 */
    private fun lookup(index: String): String =
        "var reg=window.__myaiReg;var hit=reg&&reg.map[" + JSONObject.quote(index) + "];" +
            "if(!hit||!hit.el) return 'MISS';var el=hit.el;" +
            "if(el.isConnected===false) return 'MISS';"

    private fun anonReturn(code: String): String = """
(function(){
$code
})()
"""

    private fun clickJs(index: String): String = anonReturn(
        lookup(index) +
            "try{ el.scrollIntoView({block:'center',inline:'center'}); }catch(e){}" +
            "try{ el.focus(); }catch(e){}" +
            "try{ el.click(); }catch(e){" +
            "try{ el.dispatchEvent(new MouseEvent('click',{bubbles:true,cancelable:true,view:window})); }catch(e2){ return 'ERR'; }}" +
            "return 'OK';"
    )

    /** 填字：走原生 value setter 再补发 input/change，React/Vue 这类受控输入框才认。 */
    private fun fillJs(index: String, text: String): String = anonReturn(
        lookup(index) +
            "var tag=(el.tagName||'').toLowerCase();" +
            "var editable=el.isContentEditable===true;" +
            "if(tag!=='input'&&tag!=='textarea'&&!editable) return 'NOTFIELD';" +
            "var v=" + JSONObject.quote(text) + ";" +
            "try{ el.focus(); }catch(e){}" +
            "if(tag==='input'||tag==='textarea'){" +
            "try{var d=Object.getOwnPropertyDescriptor(el.constructor.prototype,'value');" +
            "if(d&&d.set){ d.set.call(el,v); } else { el.value=v; }}" +
            "catch(e){ try{ el.value=v; }catch(e2){ return 'ERR'; } }}" +
            "else{ el.textContent=v; }" +
            "try{ el.dispatchEvent(new Event('input',{bubbles:true})); }catch(e){}" +
            "try{ el.dispatchEvent(new Event('change',{bubbles:true})); }catch(e){}" +
            "return 'OK';"
    )

    /**
     * 滚一屏再读：优先滚整页，整页不可滚（内容在某个 overflow 容器里）就滚最大的那个容器。
     * 返回滚动位置，模型据此判断「到底了没有」，不必盲目反复滚。
     */
    private fun scrollJs(direction: String): String = anonReturn(
        "var dir=" + JSONObject.quote(direction) + ";" +
            "function bestScroller(doc){" +
            "var cands=[];try{ cands=[].slice.call(doc.querySelectorAll('div,main,section,article,ul,ol')); }catch(e){ return null; }" +
            "var best=null,bestH=0;" +
            "for(var i=0;i<cands.length;i++){ var el=cands[i];" +
            "if(el.scrollHeight<=el.clientHeight+40) continue;" +
            "var st=null; try{ st=window.getComputedStyle(el); }catch(e){ continue; }" +
            "if(!st||!(/auto|scroll|overlay/).test(st.overflowY||'')) continue;" +
            "if(el.clientHeight>bestH){ bestH=el.clientHeight; best=el; }}" +
            "return best;}" +
            "var se=document.scrollingElement||document.documentElement;" +
            "var docH=Math.max(se?se.scrollHeight:0, document.body?document.body.scrollHeight:0);" +
            "var winScroll=docH>window.innerHeight+20;" +
            "var box=winScroll?null:bestScroller(document);" +
            "var before=box?box.scrollTop:(window.pageYOffset||0);" +
            "var step=Math.round((box?box.clientHeight:window.innerHeight)*0.9)||500;" +
            "if(dir==='down'){ if(box){ box.scrollTop=before+step; } else { window.scrollBy(0,step); } }" +
            "else if(dir==='up'){ if(box){ box.scrollTop=Math.max(0,before-step); } else { window.scrollBy(0,-step); } }" +
            "else if(dir==='top'){ if(box){ box.scrollTop=0; } else { window.scrollTo(0,0); } }" +
            "else { if(box){ box.scrollTop=box.scrollHeight; } else { window.scrollTo(0,docH); } }" +
            "var after=box?box.scrollTop:(window.pageYOffset||0);" +
            "var max=box?(box.scrollHeight-box.clientHeight):Math.max(0,docH-window.innerHeight);" +
            "return {y:Math.round(after),max:Math.round(max),at_end:after>=max-4,at_top:after<=4,container:box?'inner':'window'};"
    )

    fun open(context: Context, url: String, uaMode: String, timeoutMs: Long = 26000): String {
        if (Looper.myLooper() == Looper.getMainLooper())
            return JSONObject().put("error", "浏览器抓取不能在主线调用").toString()
        val op = Op(timeoutMs)
        handler.post {
            try {
                val v = ensure(context, uaMode)
                arm(op)
                lastUrl = url
                v.loadUrl(url)
            } catch (e: Exception) {
                finish(op, JSONObject().put("error",
                    "初始化失败：${e.message ?: e.javaClass.simpleName}").toString())
            }
        }
        return await(op, "打开页面超时：$url")
    }

    fun click(index: String, timeoutMs: Long = 22000): String {
        if (Looper.myLooper() == Looper.getMainLooper())
            return JSONObject().put("error", "浏览器抓取不能在主线调用").toString()
        val idx = index.trim()
        if (idx == "-1") return back(timeoutMs)
        if (idx.isEmpty()) return JSONObject().put("error",
            "缺 index：请原样照抄 actions 里的 i（形如 k3f9.12）；-1 表示返回上一页。").toString()
        val op = Op(timeoutMs, lastUrl, "click")
        handler.post {
            val v = wv
            if (v == null || lastUrl.isBlank()) {
                finish(op, JSONObject().put("error",
                    "当前没有打开的页面：请先用 browser 工具（links=buttons）打开网页，再按 actions 里的编号点击。").toString())
                return@post
            }
            try {
                begin(op)
                v.evaluateJavascript(clickJs(idx)) { raw ->
                    val res = raw?.trim('"') ?: ""
                    when {
                        res == "MISS" -> finish(op, JSONObject().put("error",
                            "编号 $idx 在页面上已不存在（可能是上一页的旧编号，或页面已变化）：请用最新一次返回的 actions 里的编号重新点。").toString())
                        res == "ERR" -> finish(op, JSONObject().put("error",
                            "编号 $idx 的元素点不动（被遮挡或不允许脚本触发），可以换个按钮或直接打开目标链接。").toString())
                        else -> {
                            // 点完先放行自动抽取：跳转时 onPageFinished 会提前触发，不跳转就走兜底计时。
                            armed = true
                            handler.removeCallbacks(settle)
                            handler.postDelayed(settle, CLICK_SETTLE_MS)
                        }
                    }
                }
            } catch (e: Exception) {
                finish(op, JSONObject().put("error",
                    "点击失败：${e.message ?: e.javaClass.simpleName}").toString())
            }
        }
        return await(op, "点击后页面刷新超时")
    }

    /** 往输入框里填字，填完把同一页面的最新 actions 交回去（下一步通常是点搜索按钮）。 */
    fun fill(index: String, text: String, timeoutMs: Long = 20000): String {
        if (Looper.myLooper() == Looper.getMainLooper())
            return JSONObject().put("error", "浏览器抓取不能在主线调用").toString()
        val idx = index.trim()
        if (idx.isEmpty() || idx == "-1") return JSONObject().put("error",
            "填字需要具体输入框的编号（原样照抄 actions 里的 i，形如 k3f9.12），不能传 -1。").toString()
        val op = Op(timeoutMs, lastUrl, "fill")
        handler.post {
            val v = wv
            if (v == null || lastUrl.isBlank()) {
                finish(op, JSONObject().put("error",
                    "当前没有打开的页面：请先用 browser 工具（links=buttons）打开网页，再往输入框里填字。").toString())
                return@post
            }
            try {
                begin(op)
                v.evaluateJavascript(fillJs(idx, text)) { raw ->
                    val res = raw?.trim('"') ?: ""
                    when (res) {
                        "MISS" -> finish(op, JSONObject().put("error",
                            "编号 $idx 在页面上已不存在（可能是上一页的旧编号）：请用最新一次返回的 actions 里的编号重新填。").toString())
                        "NOTFIELD" -> finish(op, JSONObject().put("error",
                            "编号 $idx 不是输入框（tag 为 input/textarea 才能填），要展开或跳转请用 browser_click。").toString())
                        "ERR" -> finish(op, JSONObject().put("error",
                            "编号 $idx 的输入框写不进去，可以换一个输入框或直接用 browser 打开带参数的链接。").toString())
                        else -> {
                            armed = false
                            handler.removeCallbacks(settle)
                            handler.postDelayed(settle, FILL_SETTLE_MS)
                        }
                    }
                }
            } catch (e: Exception) {
                finish(op, JSONObject().put("error",
                    "填字失败：${e.message ?: e.javaClass.simpleName}").toString())
            }
        }
        return await(op, "填字后页面响应超时")
    }

    /** 上/下滑一屏，等懒加载补完再重新抽取正文和按钮。 */
    fun scroll(direction: String, timeoutMs: Long = 20000): String {
        if (Looper.myLooper() == Looper.getMainLooper())
            return JSONObject().put("error", "浏览器抓取不能在主线调用").toString()
        val dir = direction.lowercase().trim().let {
            if (it == "up" || it == "top" || it == "bottom") it else "down"
        }
        val op = Op(timeoutMs, lastUrl, "scroll")
        handler.post {
            val v = wv
            if (v == null || lastUrl.isBlank()) {
                finish(op, JSONObject().put("error",
                    "当前没有打开的页面：请先用 browser 工具（links=buttons）打开网页。").toString())
                return@post
            }
            try {
                begin(op)
                v.evaluateJavascript(scrollJs(dir)) { raw ->
                    val info = runCatching {
                        JSONObject(JSONObject("{\"v\":$raw}").getString("v"))
                    }.getOrNull()
                    if (info == null) {
                        finish(op, JSONObject().put("error",
                            "滚屏失败：页面没有返回滚动状态，可改用 browser 打开下一页链接。").toString())
                        return@evaluateJavascript
                    }
                    op.extra = info
                    armed = false
                    handler.removeCallbacks(settle)
                    handler.postDelayed(settle, SCROLL_SETTLE_MS)
                }
            } catch (e: Exception) {
                finish(op, JSONObject().put("error",
                    "滚屏失败：${e.message ?: e.javaClass.simpleName}").toString())
            }
        }
        return await(op, "滚屏后页面响应超时")
    }

    fun back(timeoutMs: Long = 18000): String {
        if (Looper.myLooper() == Looper.getMainLooper())
            return JSONObject().put("error", "浏览器抓取不能在主线调用").toString()
        val op = Op(timeoutMs)
        handler.post {
            val v = wv
            if (v == null) {
                finish(op, JSONObject().put("error", "当前没有打开的页面，无法返回上一页。").toString())
                return@post
            }
            try {
                if (!v.canGoBack()) {
                    finish(op, JSONObject().put("error", "已经是第一页，没有上一页可返回。").toString())
                    return@post
                }
                begin(op)
                armed = true
                v.goBack()
                handler.postDelayed(settle, CLICK_SETTLE_MS + SETTLE_MS)
            } catch (e: Exception) {
                finish(op, JSONObject().put("error",
                    "返回失败：${e.message ?: e.javaClass.simpleName}").toString())
            }
        }
        return await(op, "返回上一页超时")
    }

    /** 丢弃当前会话（下次会自动新建）。 */
    fun close() {
        handler.post {
            current = null
            armed = false
            lastUrl = ""
            handler.removeCallbacks(settle)
            handler.removeCallbacks(idleClose)
            runCatching { wv?.destroy() }
            wv = null
        }
    }

    // ---- 内部 ----

    /** 开始一次操作：占位、清掉迟到计时器、挡住旧页面的 onPageFinished。 */
    private fun begin(op: Op) {
        armed = false
        current = op
        handler.removeCallbacks(settle)
        handler.removeCallbacks(idleClose)
    }

    /** open 这类操作：从加载开始就允许 onPageFinished 触发抽取。 */
    private fun arm(op: Op) {
        current = op
        armed = true
        handler.removeCallbacks(settle)
        handler.removeCallbacks(idleClose)
    }

    private fun await(op: Op, timeoutMsg: String): String {
        val got = op.latch.await(op.timeoutMs, TimeUnit.MILLISECONDS)
        val r = op.result
        if (!got || r == null) {
            // 超时要把占位清干净，否则后续操作会被这个「死」等待挡住。
            op.done = true
            if (current === op) current = null
            armed = false
            return JSONObject().put("error", timeoutMsg).toString()
        }
        return r
    }

    private fun finish(op: Op, json: String) {
        if (op.done) return
        op.done = true
        op.result = json
        op.latch.countDown()
        if (current === op) current = null
        armed = false
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensure(context: Context, uaMode: String): WebView {
        com.example.myai.data.BrowserSettings.init(context)
        val ua: String? = when (uaMode.lowercase().trim()) {
            "desktop" -> DESKTOP_UA
            "mobile" -> null
            else -> com.example.myai.data.BrowserSettings.userAgent.ifBlank { null }
        }
        wv?.let { old ->
            old.settings.userAgentString = ua
            return old
        }
        val v = WebView(context.applicationContext)
        with(v.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = ua
        }
        v.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val u = r.url?.toString() ?: return true
                return !(u.startsWith("http://") || u.startsWith("https://"))
            }

            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                if (!r.isForMainFrame && AdBlock.isAd(r.url.toString())) return AdBlock.emptyResponse()
                return null
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!url.isNullOrBlank()) lastUrl = url
                if (!armed || current == null) return
                handler.removeCallbacks(settle)
                handler.postDelayed(settle, SETTLE_MS)
            }
        }
        wv = v
        return v
    }

    /** 抽正文 + 抽可点元素，合成一条 JSON 交给调用方。 */
    private fun deliver() {
        val op = current ?: return
        val v = wv ?: return
        if (op.done) return
        op.done = true // 先占位，避免 onPageFinished 重复触发时抽两遍
        val fromUrl = op.fromUrl
        val kind = op.kind
        val extra = op.extra
        try {
            v.evaluateJavascript(WebCrawler.GRAB_JS) { raw ->
                val page = runCatching {
                    JSONObject(JSONObject("{\"v\":$raw}").getString("v"))
                }.getOrElse { JSONObject().put("text", "") }
                v.evaluateJavascript(ACTIONS_JS) { raw2 ->
                    val acts = runCatching {
                        JSONObject(JSONObject("{\"v\":$raw2}").getString("v")).optJSONArray("actions")
                    }.getOrNull() ?: JSONArray()
                    val pageUrl = page.optString("url").ifBlank { lastUrl }
                    val res = JSONObject()
                        .put("title", page.optString("title"))
                        .put("url", pageUrl)
                        .put("text", page.optString("text").take(TEXT_LIMIT))
                        .put("actions", acts)
                    if (extra != null) res.put("scroll", extra)
                    noteFor(res, pageUrl, fromUrl, acts.length(), kind, extra)
                    op.result = res.toString()
                    op.latch.countDown()
                    if (current === op) current = null
                    armed = false
                    handler.removeCallbacks(idleClose)
                    handler.postDelayed(idleClose, IDLE_CLOSE_MS)
                }
            }
        } catch (e: Exception) {
            op.result = JSONObject().put("error",
                "页面解析失败：${e.message ?: e.javaClass.simpleName}").toString()
            op.latch.countDown()
            if (current === op) current = null
            armed = false
        }
    }

    /** 给结果补一条给模型看的提示：页面没动 / 没按钮 / 像验证码墙 / 已经滚到头。 */
    private fun noteFor(res: JSONObject, pageUrl: String, fromUrl: String, actionCount: Int,
                        kind: String, extra: JSONObject?) {
        val tips = ArrayList<String>()
        if (kind == "click" && fromUrl.isNotBlank() && pageUrl == fromUrl && actionCount > 0) {
            tips.add("页面地址没变（可能是原地展开、弹窗或无反应）：先看 actions 和 text 有没有变化，别重复点同一个编号")
        }
        if (kind == "scroll" && extra != null) {
            if (extra.optBoolean("at_end")) tips.add("已经到底了，再往下滚也不会有新内容")
            if (extra.optBoolean("at_top")) tips.add("已经在页面顶部")
        }
        if (actionCount == 0) {
            tips.add("这页没抽到可点元素：可能内容还没渲染、或页面不允许脚本读取，可换个链接，或用 need_user 交回用户")
        }
        if (WebCrawler.isWallPage(res)) {
            tips.add("这页看起来是验证码/登录墙：不要硬点，用 need_user 交回用户处理")
        }
        if (tips.isNotEmpty()) res.put("note", tips.joinToString("；") + "。")
    }
}
