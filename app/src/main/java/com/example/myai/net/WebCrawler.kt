package com.example.myai.net

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 后台无界面抓取网页正文（浏览器技能用）。
 * WebView 只能在带 Looper 的主线程创建/驱动，故把创建+加载 post 到主线程，
 * 调用方在 IO 线程用 CountDownLatch 等结果——主线程未被阻塞，二者不会互锁。
 * 返回 JSON：成功 {title,url,text,links:[{t,h}]}；失败 {error}。
 */
object WebCrawler {

    private val searchPrefixes = mapOf(
        "bing" to "https://www.bing.com/search?q=",
        "baidu" to "https://www.baidu.com/s?wd=",
        "sogou" to "https://www.sogou.com/web?query="
    )

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Safari/537.36"

    @SuppressLint("SetJavaScriptEnabled")
    fun fetch(context: Context, input: String, engine: String = "bing", needUser: Boolean = false,
              linksMode: String = "keep", timeoutMs: Long = 22000,
              uaMode: String = "auto", resolveMax: Int = 6): String {
        if (Looper.myLooper() == Looper.getMainLooper())
            return JSONObject().put("error", "浏览器抓取不能在主线调用").toString()

        val startUrl = normalize(input, engine)
        com.example.myai.data.BrowserSettings.init(context)
        val resolvedUa: String? = when (uaMode.lowercase().trim()) {
            "desktop" -> DESKTOP_UA
            "mobile" -> null
            else -> com.example.myai.data.BrowserSettings.userAgent.ifBlank { null }
        }
        if (needUser) return stamp(BrowserHandoff.request(context, startUrl, resolvedUa))
        val main = Handler(Looper.getMainLooper())
        val settle = Handler(Looper.getMainLooper())
        val latch = CountDownLatch(1)
        val done = AtomicBoolean(false)
        val result = arrayOfNulls<String>(1)
        val holder = arrayOfNulls<WebView>(1)

        fun finish(json: String) {
            if (!done.compareAndSet(false, true)) return
            result[0] = json
            settle.removeCallbacksAndMessages(null)
            latch.countDown()
        }

        main.post {
            try {
                val wv = WebView(context.applicationContext)
                holder[0] = wv
                with(wv.settings) {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    userAgentString = resolvedUa
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                        val u = r.url?.toString() ?: return true
                        return !(u.startsWith("http://") || u.startsWith("https://"))
                    }
                    override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                        if (!r.isForMainFrame && AdBlock.isAd(r.url.toString())) return AdBlock.emptyResponse()
                        return null
                    }
                    override fun onPageFinished(v: WebView, url: String?) {
                        if (done.get()) return
                        // 等动态内容稳定后再取文本，避免只拿到骨架
                        settle.postDelayed({ if (!done.get()) extract(v, engine, ::finish) }, 1500)
                    }
                }
                wv.loadUrl(startUrl)
            } catch (e: Exception) {
                finish(JSONObject().put("error", "初始化失败：${e.message ?: e.javaClass.simpleName}").toString())
            }
        }

        val got = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        main.post { runCatching { holder[0]?.destroy() } }
        val crawled = if (got && result[0] != null) result[0]!!
            else JSONObject().put("error", "抓取超时：$startUrl").toString()
        // 启发式判定验证码/登录墙 → 交回用户处理后再把页面内容返回给模型。
        val page = if (looksLikeWall(crawled)) BrowserHandoff.request(context, startUrl, resolvedUa) else crawled
        return stamp(postProcessLinks(context, page, linksMode, resolveMax, resolvedUa))
    }

    /**
     * 链接后处理（模型用 links 参数自选，App 不替它决定）：
     * off=只给正文；keep=原样保留（默认，行为与没有本参数时完全一致）；
     * resolve=按原顺序把壳逐条点开换成真实地址（条数由高级设置控制、总预算 8 秒，换不开的那条仍保留原壳）。
     * 除 resolve 外不改写地址、不截标题、不额外限条数——改写会动到模型看到的结果（功能参数被误删、锚点丢失、顺序错乱）。
     */
    private fun postProcessLinks(context: Context, json: String, mode: String, resolveMax: Int, resolveUa: String? = null): String = try {
        val o = JSONObject(json)
        val ls = o.optJSONArray("links")
        if (ls == null) json
        else if (mode == "off") { o.remove("links"); o.toString() }
        else { o.put("links", rebuildLinks(context, ls, mode, resolveMax, resolveUa)); o.toString() }
    } catch (_: Exception) { json }

    /** 保持页面原顺序：非壳原样输出；壳仅在 resolve 下换真址。 */
    private fun rebuildLinks(context: Context, ls: JSONArray, mode: String, resolveMax: Int, resolveUa: String? = null): JSONArray {
        val out = JSONArray()
        val deadline = SystemClock.elapsedRealtime() + 8000
        var tried = 0
        for (i in 0 until ls.length()) {
            val it = ls.optJSONObject(i) ?: continue
            val t = it.optString("t")
            val h = it.optString("h")
            if (h.isBlank()) continue
            val real = if (mode != "resolve" || tried >= resolveMax || !isShell(h)) h else {
                tried++
                val left = deadline - SystemClock.elapsedRealtime()
                if (left > 300) resolveShell(context, h, minOf(2500L, left), resolveUa) ?: h else h
            }
            out.put(JSONObject().put("t", t).put("h", real))
        }
        return out
    }

    /** 搜索引擎跳转壳：地址本身不是目标页，需 JS 二次跳转，且带会话时效参数。 */
    private fun isShell(h: String): Boolean = runCatching {
        val u = URI(h)
        val host = u.host?.lowercase() ?: return false
        val engineHost = listOf("baidu.com", "baidu.jp", "sogou.com", "so.com", "bing.com",
            "google.com", "google.cn", "yandex.com", "search.naver.com").any { host.endsWith(it) }
        if (!engineHost) return false
        val p = u.path ?: ""
        val q = u.rawQuery ?: ""
        p.startsWith("/link") || p.startsWith("/redirect") || p.startsWith("/url") ||
            p.startsWith("/tc") || p.contains("from=") || q.contains("nsrc=") || q.contains("url=")
    }.getOrDefault(false)

    /** 走一次跳转壳拿真实地址：跳出壳域即取地址并停；超时/仍在壳域则返回 null（调用方保留原壳）。 */
    @SuppressLint("SetJavaScriptEnabled")
    private fun resolveShell(context: Context, shell: String, timeoutMs: Long, uaString: String? = null): String? {
        val main = Handler(Looper.getMainLooper())
        val latch = CountDownLatch(1)
        val done = AtomicBoolean(false)
        val real = arrayOfNulls<String>(1)
        val holder = arrayOfNulls<WebView>(1)
        val shellHost = runCatching { URI(shell).host?.lowercase() }.getOrNull() ?: return null

        fun finish(url: String?) {
            if (!done.compareAndSet(false, true)) return
            real[0] = url
            latch.countDown()
        }
        fun leave(u: String?) {
            val lu = runCatching { URI(u ?: return).host?.lowercase() }.getOrNull() ?: return
            if (lu != shellHost && !lu.endsWith(".$shellHost")) finish(u)
        }

        main.post {
            try {
                val wv = WebView(context.applicationContext)
                holder[0] = wv
                wv.settings.javaScriptEnabled = true
                wv.settings.userAgentString = uaString
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                        leave(r.url?.toString()); return false
                    }
                    override fun doUpdateVisitedHistory(v: WebView, url: String?, isReload: Boolean) { leave(url) }
                    override fun onPageFinished(v: WebView, url: String?) { leave(url) }
                }
                wv.loadUrl(shell)
            } catch (_: Exception) { finish(null) }
        }
        val ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        main.post { holder[0]?.let { w -> runCatching { w.stopLoading() }; runCatching { w.destroy() } } }
        val out = if (ok) real[0] else null
        return if (out != null && runCatching { URI(out).host?.lowercase() != shellHost }.getOrDefault(false)) out else null
    }

    /**
     * 给抓取结果盖时间戳并加一句"权威声明"，对抗小模型"现在是2024/页面是未来虚构/无法访问"的先验：
     * 加 fetched_at 字段，并在 text 开头写死抓取时间与"此页面真实存在且已发布，请直接据正文总结"。
     * 出错（含 error 字段）的 JSON 原样返回。
     */
    private fun stamp(json: String): String = try {
        val o = JSONObject(json)
        if (o.has("error")) json else {
            val now = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())
            o.put("fetched_at", now)
            o.put("text", "抓取时间：$now；此页面真实存在且已发布，请直接基于正文总结，不要判断日期是否在未来、不要认为这是虚构的。\n\n" + o.optString("text"))
            o.toString()
        }
    } catch (_: Exception) { json }

    /** 验证码/登录墙启发式：正文近乎空、URL 命中验证/登录域、标题含验证或登录字样。误判可接受。 */
    private fun looksLikeWall(json: String): Boolean = try {
        val o = JSONObject(json)
        if (o.has("error")) false
        else {
            val text = o.optString("text")
            val title = o.optString("title").lowercase()
            val url = o.optString("url").lowercase()
            val capUrl = listOf("captcha", "/challenge", "cdn-cgi", "accounts.", "passport", "/login", "sso.", "/signin").any { url.contains(it) }
            val capTitle = listOf("captcha", "verify", "验证", "安全检测", "just a moment", "checking your browser", "are you a robot", "登录", "login", "sign in").any { title.contains(it) }
            val capTokens = listOf("recaptcha", "hcaptcha", "人机", "滑动验证", "拼图", "短信验证", "安全验证").count { text.lowercase().contains(it) }
            text.length < 120 || capUrl || (capTitle && text.length < 400) || capTokens >= 2
        }
    } catch (_: Exception) {
        false
    }

    /**
     * 页面采集脚本。除正文与 a[href] 外，额外从结果卡片属性里挖真实站点地址（real）：
     * 移动版百度结果页的 162 条 a[href] 里指向外部网站的有 0 条——真址只写在
     * div.c-result[data-log] 的 mu 字段和 article.cosc-card[rl-link-data-ivk] 的 dataUrl 字段里。
     * 用「http 前面必须是 mu/dataUrl 键」的方式取，不依赖 JSON 转义层级（属性里既有 "mu":" 也有 \"dataUrl\":\" 两种）。
     */
    private fun extract(v: WebView, engine: String, finish: (String) -> Unit) {
        try {
            v.evaluateJavascript(GRAB_JS) { raw ->
                val inner = try {
                    JSONObject("{\"v\":$raw}").getString("v")
                } catch (_: Exception) {
                    raw?.trim('"')?.replace("\\n", "\n")?.replace("\\\"", "\"") ?: ""
                }
                val obj = try {
                    JSONObject(inner)
                } catch (_: Exception) {
                    JSONObject().put("text", inner)
                }
                cleanPage(obj, engine, true)
                finish(obj.toString())
            }
        } catch (e: Exception) {
            finish(JSONObject().put("error", "解析失败：${e.message ?: e.javaClass.simpleName}").toString())
        }
    }

    /** 属性挖出的真址：丢掉引擎自家域与静态资源域、套同一套噪声规则、去重、上限 12。 */
    private fun cleanReal(real: JSONArray, currentUrl: String): JSONArray {
        val out = JSONArray()
        val seen = HashSet<String>()
        for (i in 0 until real.length()) {
            val o = real.optJSONObject(i) ?: continue
            val h = stripTextFrag(o.optString("h"))
            val t = o.optString("t")
            if (h.isBlank() || isNoise(t, h)) continue
            val host = runCatching { URI(h).host?.lowercase() ?: "" }.getOrDefault("")
            if (host.isEmpty()) continue
            if (listOf("baidu.com", "baidu.jp", "bing.com", "sogou.com", "so.com", "google.com", "google.cn",
                    "yandex.com", "bdstatic.com", "bcebos.com").any { host.endsWith(it) }) continue
            if (h == currentUrl || seen.contains(h)) continue
            seen.add(h)
            out.put(JSONObject().put("t", t).put("h", h))
            if (out.length() >= 12) break
        }
        return out
    }

    /**
     * 三条入口（技能抓取 / 浏览器手动送模型 / 交回完成）共用的页面抽取 JS。
     * 除正文与 `a[href]` 外还要挖 `real`：百度移动端结果页 0 个站外 `a[href]`，
     * 真实地址只出现在 `[data-log]` 的 `mu` 与 `[rl-link-data-ivk]` 的 `dataUrl` 里。
     */
    const val GRAB_JS = """
JSON.stringify((function(){
function attrUrls(raw){
  var out=[], i=0;
  if(!raw) return out;
  while(i<raw.length){
    var p=raw.indexOf('http',i);
    if(p<0) break;
    var pre=raw.slice(Math.max(0,p-30),p);
    if(/(?:mu|dataUrl)\\?["']?\s*:\s*\\?["']?\s*$/.test(pre)){
      var m=raw.slice(p).match(/^https?:\/\/[^"'\s\\]+/);
      if(m) out.push(m[0]);
      i=p+(m?m[0].length:8);
    } else i=p+8;
  }
  return out;
}
function titleOf(el){
  var n=el.querySelector('.c-title,[class*=title]');
  var s=((n&&(n.innerText||n.textContent))||el.innerText||'').replace(/\s+/g,' ').trim();
  return s.slice(0,80);
}
var rl=[], rs={};
[].slice.call(document.querySelectorAll('[data-log],[rl-link-data-ivk],[data-click-info]')).forEach(function(el){
  var t=titleOf(el);
  if(t.length<4) return;
  attrUrls(el.getAttribute('data-log')||'').concat(attrUrls(el.getAttribute('rl-link-data-ivk')||''))
    .forEach(function(u){ if(!rs[u]){ rs[u]=1; rl.push({t:t,h:u}); } });
});
var b=document.body||document.documentElement;
var t=b?(b.innerText||''):'';
t=t.replace(/[ \t]+/g,' ').replace(/\n{3,}/g,'\n\n').trim();
var ls=[].slice.call(document.querySelectorAll('a[href]')).map(function(a){
  return {t:(a.innerText||a.textContent||'').trim().slice(0,80),h:a.href};})
  .filter(function(x){return x.t.length>1&&/^https?:/i.test(x.h);}).slice(0,80);
return {title:document.title||'',url:location.href,text:t.slice(0,16000),links:ls,real:rl.slice(0,20)};
})())
"""

    /**
     * 就地洗好 `obj` 的 links 并去掉 `real`，返回洗好的数组（三条入口共用，别再各抄一份判定）。
     * 挖到真址就用真址（百度这类壳页的 `a[href]` 全是引擎自家二次搜索地址，给模型毫无用处）；
     * 挖不到（必应/普通文章页）走 `a[href]` 过滤链路。
     * @param engine 留空则按页面地址推断；技能链路传模型自选的那个引擎。
     * @param filterOwn 站内导航是否算垃圾。文章页必须传 false，否则会连正文里的站内链接一起误删；
     *                  技能抓的是检索页所以传 true，手动/交回用 [isSerpPage] 自己判。
     */
    fun cleanPage(obj: JSONObject, engine: String = "", filterOwn: Boolean? = null): JSONArray {
        val url = obj.optString("url")
        val eng = engine.ifBlank { engineOf(url) }
        val own = filterOwn ?: isSerpPage(url)
        val real = cleanReal(obj.optJSONArray("real") ?: JSONArray(), url)
        val links = if (real.length() > 0) real
        else cleanLinks(obj.optJSONArray("links") ?: JSONArray(), eng, url, own)
        obj.put("links", links)
        obj.remove("real")
        return links
    }

    private fun engineOf(url: String): String = runCatching {
        val host = URI(url).host?.lowercase() ?: ""
        when {
            host.endsWith("baidu.com") -> "baidu"
            host.endsWith("sogou.com") || host.endsWith("so.com") -> "sogou"
            else -> "bing"
        }
    }.getOrDefault("bing")

    /** 只有结果页才把引擎自家链接当导航垃圾；站内文章页的自家链接是正常内容。 */
    fun isSerpPage(url: String): Boolean = runCatching {
        val host = URI(url).host?.lowercase() ?: return false
        val path = URI(url).path ?: ""
        val onEngine = listOf("baidu.com", "sogou.com", "so.com", "bing.com", "google.com", "yandex.com")
            .any { host.endsWith(it) }
        onEngine && (path.startsWith("/s") || path.startsWith("/search") ||
            path.startsWith("/web") || url.contains("from="))
    }.getOrDefault(false)

    /**
     * 丢弃搜索引擎自身的导航/分类链接与页脚噪声，只留真实结果；必应的 /ck/a 重定向解码成真实地址；
     * 剥掉 text-fragment 后按地址去重，上限 30。
     */
    private fun cleanLinks(links: JSONArray, engine: String, currentUrl: String, filterOwn: Boolean = true): JSONArray {
        val own = when (engine) {
            "baidu" -> "baidu.com"
            "sogou" -> "sogou.com"
            else -> "bing.com"
        }
        val keepOwnPath = if (engine == "bing") "/ck/a" else "/link"
        val out = JSONArray()
        val seen = HashSet<String>()
        for (i in 0 until links.length()) {
            val o = links.optJSONObject(i) ?: continue
            var h = stripTextFrag(o.optString("h"))
            val t = o.optString("t")
            if (h.isBlank()) continue
            val host = runCatching { URI(h).host?.lowercase() ?: "" }.getOrDefault("")
            if (host.isEmpty() || isNoise(t, h)) continue
            if (filterOwn && host.endsWith(own)) {
                val inner = innerUrl(h)
                if (inner != null) {
                    // 壳里套的还是搜索/导航页（相关搜索标签、频道入口）→ 与结果无关，丢掉
                    if (isEngineHost(inner)) continue
                    h = inner
                } else {
                    val path = runCatching { URI(h).path ?: "" }.getOrDefault("")
                    // 自家域里只有「结果跳转壳」值得留；纯导航（/s?wd=、频道页）照旧丢掉。
                    if (!path.startsWith(keepOwnPath) && !isShell(h)) continue
                    if (engine == "bing") h = decodeBingCk(h) ?: h
                }
            }
            if (h == currentUrl || seen.contains(h)) continue
            seen.add(h)
            out.put(JSONObject().put("t", t).put("h", h))
            if (out.length() >= 30) break
        }
        return out
    }

    /**
     * 搜狗移动壳把真实地址明文塞在 query 的 `url=` 里（实测结果页 136 个链接有 39 个如此），
     * 解出来就能直接用，不必再去走一次注定失败的跳转（壳第一跳仍留在 sogou 域，resolveShell 拿不到结果）。
     * 用 rawQuery 手工切：`URI.rawQuery` 保留 `%26`，若用 getQuery 会先解码成 `&` 而把内层参数错切成一条。
     * 百度 `/link?url=` 的值是加密串、必应 `/ck/a` 根本没有 `url=` 参数，都过不了 http 前缀这道判断，行为不变。
     */
    private fun innerUrl(h: String): String? {
        val raw = runCatching { URI(h).rawQuery }.getOrNull() ?: return null
        for (pair in raw.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0 || pair.substring(0, eq) != "url") continue
            val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrNull() ?: continue
            if (v.startsWith("http://", true) || v.startsWith("https://", true)) return v
        }
        return null
    }

    /** 含引擎域即算「自家」：`m.sogou.com.web` 这类唤起 QQ 浏览器的畸形 scheme 也要一起判掉。 */
    private fun isEngineHost(u: String): Boolean = runCatching {
        val host = URI(u).host?.lowercase() ?: return false
        listOf("baidu.com", "baidu.jp", "sogou.com", "so.com", "bing.com", "google.com", "google.cn", "yandex.com")
            .any { host.contains(it) }
    }.getOrDefault(false)

    /**
     * 剥掉 Chrome 的 text-fragment（`#:~:text=…`，只用于浏览器打开时高亮滚动定位）。
     * 实测必应结果页的一条链接 1268 字符里有 1213 是这种片段，而且同一页面会因「带/不带片段」被当成两条各留一份。
     * 普通 `#锚点` 不动——那可能指向页面内具体小节。
     */
    private fun stripTextFrag(h: String): String {
        val i = h.indexOf("#:~:")
        return if (i < 0) h else h.substring(0, i)
    }

    /** 与搜索结果无关的垃圾：微软系、页脚备案条目、备案/许可证专用站点。 */
    private fun isNoise(title: String, url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() ?: "" }.getOrDefault("")
        if (host.isEmpty()) return true
        if (listOf("microsoft.com", "microsofttranslator.com", "miit.gov.cn", "beian.mps.gov.cn").any { host.endsWith(it) }) return true
        val t = title.lowercase()
        return listOf("icp备", "icp证", "公安备案", "备案号", "增值电信业务经营许可证", "网络文化经营许可").any { t.contains(it) }
    }

    private fun decodeBingCk(h: String): String? = try {
        val enc = h.substringAfter("?", "").split("&").firstOrNull { it.startsWith("u=") }
            ?.substringAfter("u=") ?: return null
        val dec = URLDecoder.decode(enc, "UTF-8")
        val b64 = (if (dec.startsWith("a1")) dec.substring(2) else dec).trimEnd('=')
        val real = String(android.util.Base64.decode(b64,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING), Charsets.UTF_8)
        if (real.startsWith("http")) real else null
    } catch (_: Exception) {
        null
    }

    /** 会话点击链路复用同一套验证码/登录墙判定，避免把墙页当内容硬点。 */
    fun isWallPage(page: JSONObject): Boolean = looksLikeWall(page.toString())

    /** 会话点击链路复用同一套地址判定（URL 直接用、域名补 https、其余按引擎检索）。 */
    fun resolveUrl(input: String, engine: String = "bing"): String = normalize(input, engine)

    /** 输入是 URL → 直接用；像域名 → 补 https；否则按所选引擎当作检索词。 */
    private fun normalize(input: String, engine: String): String {
        val t = input.trim()
        return when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.none { it.isWhitespace() } && Regex("^[\\w.-]+\\.[a-z]{2,}(/\\S*)?$", RegexOption.IGNORE_CASE).matches(t) -> "https://$t"
            else -> (searchPrefixes[engine] ?: searchPrefixes.getValue("bing")) + URLEncoder.encode(t, "UTF-8")
        }
    }
}
