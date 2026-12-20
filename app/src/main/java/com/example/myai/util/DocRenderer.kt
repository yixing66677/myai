package com.example.myai.util

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 一次渲染的收口。`pages` 装逐页 JPEG 原始字节（不在这解码，交给调用方压到 1568 长边再回收，
 * 免得几十页位图同时在堆上）；`texts` 装 .xls 这类「只出文字不出图」的文档按工作表切好的正文；
 * `fatal`/`note`/`pageErrs` 让调用方能如实说明少了哪几页。
 */
class DocRenderLog {
    val pages: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
    val pageOrder: MutableList<Int> = Collections.synchronizedList(ArrayList())
    val texts: MutableList<String> = Collections.synchronizedList(ArrayList())
    val pageErrs: MutableList<String> = Collections.synchronizedList(ArrayList())
    val logs: MutableList<String> = Collections.synchronizedList(ArrayList())
    val stop = AtomicBoolean(false)
    val finished = CountDownLatch(1)
    @Volatile var expectedWorkers = 1
    private val workersDone = AtomicInteger(0)
    @Volatile var note: String? = null
    @Volatile var fatal: String? = null
    /** 实际读到的文档字节数，调用方没给大小时用它兜底。 */
    @Volatile var docBytes: Long = 0L
    var onStage: ((String) -> Unit)? = null

    fun log(s: String) { if (logs.size < 400) logs.add(s) }
    fun totalBytes(): Long = pages.sumOf { it.size.toLong() }
    /** 出过东西没有——图路线看 pages，文字路线看 texts，两条都空才算这次渲染失败。 */
    fun produced(): Boolean = pages.isNotEmpty() || texts.isNotEmpty()

    /** 多 WebView 并行时按完成工作者计数；单工作者=1，行为与旧版一致。 */
    fun workerDone() {
        if (workersDone.incrementAndGet() >= expectedWorkers) finished.countDown()
    }

    /** 并行完成页序是乱的，回填成 0..N-1 供调用方按页号使用。 */
    fun sortPages() {
        synchronized(pages) {
            val pairs = pages.zip(pageOrder).sortedBy { it.second }
            pages.clear()
            pages.addAll(pairs.map { it.first })
        }
    }
}

/**
 * 本机把 docx/pptx 渲染成一张张图片：页面挂在自造的 https 域名上由 shouldInterceptRequest 喂，
 * 文档字节走 /doc.bin，除这两类以外的请求一律挡掉——既省掉字体联网的等待，也保证文档内容不外发。
 * 成图在 JS 侧就压成 JPEG 回传，全程不截屏（避开 WebView 离屏 draw() 出空白图那个坑）。
 */
object DocRenderer {

    private const val HOST = "docrender.local"
    private const val VIEW_W = 1180
    private const val VIEW_H = 1700
    private const val CREATE_MS = 8_000L
    /** 单份文档落缓存的上限：再大就不值得走图片路线了，而且解析本身也快顶不住。 */
    private const val MAX_DOC_BYTES = 80L * 1024 * 1024

    /** 阻塞直到出图/失败/超时；返回是否拿到了图。必须在非主线程调用（内部要等主线程干活）。 */
    fun render(ctx: Context, src: Uri, kind: String, maxPages: Int, budgetMs: Long, log: DocRenderLog): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            log.fatal = "渲染不能在主线程发起（会把自己等死）"
            log.finished.countDown()
            return false
        }
        val main = Handler(Looper.getMainLooper())
        val created = CountDownLatch(1)
        // 多 WebView 并行在该 Chromium 上会被串行化且互相抢布局，实测 29 页从 15s 退到 63s；
        // 保留单工作者顺序渲染，页序字段仍供未来真正并行实现使用。
        val workers = 1
        log.expectedWorkers = workers
        val wvRefs = arrayOfNulls<WebView>(workers)
        val hosts = ArrayList<FrameLayout>()
        main.post {
            runCatching {
                val app = ctx.applicationContext
                val anchor = (ctx as? Activity)?.window?.decorView as? ViewGroup
                val host = FrameLayout(app)
                host.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0)
                anchor?.addView(host)
                hosts.add(host)
                for (idx in 0 until workers) {
                    val wv = WebView(app)
                    wv.setBackgroundColor(Color.WHITE)
                    wv.settings.javaScriptEnabled = true
                    wv.settings.useWideViewPort = true
                    wv.settings.allowFileAccess = false
                    wv.settings.allowContentAccess = false
                    wv.settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    wv.isHorizontalScrollBarEnabled = false
                    wv.isVerticalScrollBarEnabled = false
                    wv.webViewClient = Client(app, src, log)
                    wv.addJavascriptInterface(Bridge(log, maxPages), "AndroidDoc")
                    if (anchor != null) {
                        // 容器高度压成 0 挂进窗口：屏幕上看不到东西，但 Chromium 认为页面可见，
                        // 排版和定时器才照常跑；没有 Activity 时退回下面手动 measure/layout。
                        host.addView(wv, FrameLayout.LayoutParams(VIEW_W, VIEW_H))
                    } else {
                        wv.measure(
                            View.MeasureSpec.makeMeasureSpec(VIEW_W, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(VIEW_H, View.MeasureSpec.EXACTLY)
                        )
                        wv.layout(0, 0, VIEW_W, VIEW_H)
                    }
                    wvRefs[idx] = wv
                }
            }.onFailure {
                log.fatal = "建渲染视图失败：${it.message ?: it.javaClass.simpleName}"
                log.finished.countDown()
            }
            created.countDown()
        }
        created.await(CREATE_MS, TimeUnit.MILLISECONDS)
        if (wvRefs.any { it == null }) {
            if (log.fatal == null) {
                log.fatal = "渲染视图 ${CREATE_MS / 1000} 秒没建起来（WebView 组件可能不可用）"
                log.finished.countDown()
            }
            main.post { hosts.forEach { runCatching { (it.parent as? ViewGroup)?.removeView(it) } } }
            return false
        }
        main.post {
            for (idx in 0 until workers) {
                val wv = wvRefs[idx] ?: continue
                val from = if (workers == 1) 0 else idx * maxPages / workers
                val to = if (workers == 1) maxPages else (idx + 1) * maxPages / workers
                runCatching { wv.loadUrl("https://$HOST/index.html?kind=$kind&max=$maxPages&from=$from&to=$to") }
                    .onFailure { log.fatal = "加载渲染页失败：${it.message}"; log.workerDone() }
            }
        }
        if (!log.finished.await(budgetMs, TimeUnit.MILLISECONDS)) {
            log.stop.set(true)
            if (!log.produced()) log.fatal = log.fatal ?: "渲染超时：${budgetMs / 1000} 秒没出任何东西"
            else log.note = log.note ?: "到时间了，只出了 ${log.pages.size} 页 / ${log.texts.size} 个工作表就收手"
            log.finished.countDown()
        }
        log.sortPages()
        main.post {
            for (wv in wvRefs) {
                if (wv == null) continue
                runCatching { wv.removeJavascriptInterface("AndroidDoc") }
                runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
                runCatching { wv.destroy() }
            }
            hosts.forEach { runCatching { (it.parent as? ViewGroup)?.removeView(it) } }
        }
        return log.produced() && log.fatal == null
    }

    /** JS 侧的落点：只在 JavaBridge 线程被调，收字节、记日志，不碰界面。 */
    private class Bridge(private val log: DocRenderLog, private val maxPages: Int) {

        @JavascriptInterface
        fun log(m: String) { log.log(m); android.util.Log.i("MyAI", "docrender: $m") }

        @JavascriptInterface
        fun shouldStop(): Boolean = log.stop.get()

        @JavascriptInterface
        fun fail(m: String) {
            if (!log.produced()) log.fatal = m else log.note = (log.note ?: "") + " / $m"
            log.workerDone()
        }

        @JavascriptInterface
        fun done(n: Int, note: String) {
            log.note = note
            log.workerDone()
        }

        @JavascriptInterface
        fun pageErr(i: Int, m: String) { log.pageErrs.add("第${i + 1}页：$m") }

        @JavascriptInterface
        fun textErr(i: Int, m: String) { log.pageErrs.add("第${i + 1}个工作表：$m") }

        private var chunkTextPage = -1
        private val chunkTextBuf = StringBuilder()

        /** 文字通道（.xls 这类）：和图一样按块过桥，整串一次传会撞 binder 1MB。 */
        @Synchronized
        @JavascriptInterface
        fun textChunk(i: Int, part: String, last: Boolean) {
            if (log.stop.get() || log.texts.size >= maxPages) { chunkTextPage = -1; chunkTextBuf.setLength(0); return }
            if (i != chunkTextPage) { chunkTextBuf.setLength(0); chunkTextPage = i }
            chunkTextBuf.append(part)
            if (!last) return
            val body = chunkTextBuf.toString()
            chunkTextBuf.setLength(0)
            chunkTextPage = -1
            if (body.isBlank()) { log.pageErrs.add("第${i + 1}个工作表是空的"); return }
            log.texts.add(body)
            log.onStage?.invoke("已读第 ${log.texts.size} 个工作表 · ${body.length} 字")
        }

        private var chunkPage = -1
        private val chunkBuf = StringBuilder()

        /** JS 侧把一页 base64 切成多块送（整块会撞 binder 1MB），最后一块才拼接解码。 */
        @Synchronized
        @JavascriptInterface
        fun pageChunk(i: Int, part: String, last: Boolean, w: Int, h: Int) {
            if (log.stop.get() || log.pages.size >= maxPages) { chunkPage = -1; chunkBuf.setLength(0); return }
            if (i != chunkPage) { chunkBuf.setLength(0); chunkPage = i }
            chunkBuf.append(part)
            if (!last) return
            val b64 = chunkBuf.toString()
            chunkBuf.setLength(0)
            chunkPage = -1
            decode(i, b64, w, h)
        }

        private fun decode(i: Int, b64: String, w: Int, h: Int) {
            val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
            // 空白页压出来也有几 KB，几十字节的必然是渲染成了空画布，按失败记而不是装作一页。
            if (bytes == null || bytes.size < 1024) {
                log.pageErrs.add("第${i + 1}页回传的图不可用（${bytes?.size ?: 0} 字节，$w×$h）")
                return
            }
            log.pages.add(bytes)
            log.pageOrder.add(i)
            log.onStage?.invoke("已出第 ${log.pages.size} 页 · ${w}×$h · ${bytes.size / 1024}KB")
        }
    }

    private class Client(private val app: Context, private val src: Uri, private val log: DocRenderLog) : WebViewClient() {

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url
            when (url.scheme) {
                "data", "blob" -> return null
                "https" -> if (url.host != HOST) return refused("外部域名")
                else -> return refused("非本地协议")
            }
            val path = url.path ?: "/"
            val stream = if (path == "/doc.bin") openDoc() else asset(path)
            return if (stream == null) refused("没有这个资源：$path")
            else WebResourceResponse(mimeOf(path), null, stream).apply {
                setResponseHeaders(mapOf("Cache-Control" to "no-store"))
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.url.host == HOST) log.log("渲染页加载出错：${error.errorCode} ${request.url.path}")
        }

        private fun refused(why: String): WebResourceResponse {
            log.log("挡掉请求（$why）")
            val res = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            res.setStatusCodeAndReasonPhrase(404, "Not Found")
            res.setResponseHeaders(mapOf("Access-Control-Allow-Origin" to "*"))
            return res
        }

        private fun asset(path: String): InputStream? =
            runCatching { app.assets.open("docview" + if (path == "/") "/index.html" else path) }.getOrNull()

        /** content:// 的流只能读一遍，先整份落到缓存，返回的流一关就把它删掉。 */
        private fun openDoc(): InputStream? {
            if (src.scheme == "file") {
                val p = src.path ?: return null
                val f = File(p)
                if (!f.isFile || f.length() > MAX_DOC_BYTES) return null
                log.docBytes = f.length()
                return runCatching { FileInputStream(f) }.getOrNull()
            }
            val tmp = File(app.cacheDir, "docrender-${System.nanoTime()}${suffix()}")
            return runCatching {
                val ins = app.contentResolver.openInputStream(src) ?: return null
                var written = 0L
                FileOutputStream(tmp).use { out ->
                    ins.use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            written += n
                            if (written > MAX_DOC_BYTES) throw IllegalStateException("文档超过 ${MAX_DOC_BYTES / 1024 / 1024}MB")
                        }
                    }
                }
                log.docBytes = written
                object : FileInputStream(tmp) {
                    override fun close() {
                        runCatching { super.close() }
                        runCatching { tmp.delete() }
                    }
                }
            }.onFailure {
                runCatching { tmp.delete() }
                log.log("文档取字节失败：${it.message}")
            }.getOrNull()
        }

        private fun suffix(): String {
            val e = src.lastPathSegment.orEmpty().substringAfterLast('.', "").lowercase()
            return if (e.length in 1..5) ".$e" else ".bin"
        }
    }

    private fun mimeOf(path: String): String = when (path.substringAfterLast('.', "")) {
        "html" -> "text/html"
        "js" -> "application/javascript"
        "css" -> "text/css"
        else -> "application/octet-stream"
    }
}
