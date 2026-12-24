package com.example.myai

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import com.example.myai.databinding.ActivityBrowserBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.net.URLEncoder

/**
 * 内嵌浏览器（最简）：地址栏 + 引擎切换 + 字号 + 整体缩放 + 加载进度条/转圈；无下载（不设 DownloadListener，且只放行 http/https 导航）。
 * 右上三点溢出菜单两项：把当前页面正文「送给模型1（原文）」/「送给模型2（压缩后）」——
 * 这里只负责抓取页面正文并通过结果 Intent 交回 MainActivity 作为「网页附件」；是否压缩由 MainActivity 用模型2处理。
 * 另一项「浏览附件」走本机文档读取（docx/pptx 用 DocRenderer 排版出图、pdf 用 PDFBox 出图、
 * xls/xlsx 用 SheetJS 出表格），用来在没有聊天的情况下亲眼确认这台机器支持到什么程度。
 */
class BrowserActivity : AppCompatActivity() {

    private lateinit var b: ActivityBrowserBinding

    /** 扫一扫：只认条码。识别到网址直接在本页打开，其他内容弹窗给出，可复制。 */
    private val scanLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val text = result.data?.getStringExtra(ScanActivity.EXTRA_TEXT)?.trim().orEmpty()
        if (text.isEmpty()) return@registerForActivityResult
        handleScanText(text)
    }

    /** 浏览历史：选中一条后把 URL 带回当前浏览器继续打开。 */
    private val historyLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val url = result.data?.getStringExtra(BrowserHistoryActivity.EXTRA_OPEN_URL)?.trim().orEmpty()
        if (url.isEmpty()) return@registerForActivityResult
        b.etAddr.setText(url)
        resetLoading()
        b.web.loadUrl(url)
    }

    private fun handleScanText(text: String) {
        val url = when {
            text.startsWith("http://", true) || text.startsWith("https://", true) -> text
            text.startsWith("www.", true) -> "https://$text"
            else -> null
        }
        if (url != null) {
            b.etAddr.setText(url)
            b.web.loadUrl(url)
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("扫描结果")
            .setMessage(text)
            .setPositiveButton("复制") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("扫码结果", text))
                android.widget.Toast.makeText(this, "已复制", android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private val engines = listOf(
        "必应" to "https://www.bing.com/search?q=",
        "百度" to "https://www.baidu.com/s?wd=",
        "搜狗" to "https://www.sogou.com/web?query="
    )
    private var engineIdx = 0
    private var fontZoom = 100
    /** 整体页面缩放（web.pageZoom 百分比），不受 zoomOut 的 100% 下限限制，可缩到 25%。 */
    private var pageZoomPct = 100
    /** 当前已生效的 UA（空串 = 系统默认）；设置页改过之后用它判断要不要重新加载页面。 */
    private var appliedUa = ""
    // 交回模式：模型让用户处理验证码/登录时由 BrowserHandoff 拉起，顶部显示「完成并交回模型」。
    private var handoff = false
    private var lastMainFrameFailed = false
    private var handoffResolved = false
    private var handoffUrl = ""
    // 预览模式：把模型生成的 HTML 直接喂给 WebView（本地内容，不走网络、不写缓存）。
    private var preview = false
    // 浏览附件模式：本机把 docx/pptx 排成逐页图片就地看。图只活在 docPages 里，由私有域名喂给 WebView。
    private var docView = false
    private var docUri: Uri? = null
    private var docName = ""
    private val docPages = ArrayList<ByteArray>()
    // 聊天里点文档附件进来的「逐页图预览」：页图已在本机生成好（附件里存着），直接复用浏览附件的展示页。
    private var pagesPreview = false
    private var previewPages: List<com.example.myai.data.Attachment> = emptyList()
    private var previewAttachment: com.example.myai.data.Attachment? = null
    private val previewPageBytes = HashMap<Int, ByteArray>()
    // 聊天里点表格附件进来的预览：文字（含图表摘要）已在附件里，图片是 inlineImages。
    private var sheetPreview = false
    private var sheetName = ""
    private var sheetText = ""
    private var sheetImages: List<com.example.myai.data.Attachment> = emptyList()

    /** 系统文件选择器：选完在本机另起一个浏览器实例渲染，这样返回键还能回到刚才 browse 的页面。 */
    private val pickAttach = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) browsePicked(uri)
    }

    companion object {
        /** 逐页图片的私有域名：只有本 Activity 自己发起的请求会被拦下喂图，页面里没有任何外链。 */
        private const val DOC_HOST = "docview.local"
        /** 预览页数上限（设置→高级功能→「浏览附件的预览页数上限」，默认 60）。只给人看，不受发送体积预算约束。 */
        private val DOC_MAX_PAGES: Int
            get() = com.example.myai.data.Store.config.previewPageLimit.coerceIn(1, 300)
        /**
         * 「浏览附件」认的格式：docx/pptx 走本机排版出图，pdf 走 PDFBox 出图，
         * xls/xlsx 走 SheetJS 出表格文字（ Spreadsheet 排版意义不大，看数据本身）。
         */
        private val BROWSE_EXT = setOf("docx", "doc", "pptx", "ppt", "pdf", "xls", "xlsx")

        /**
         * 待预览的 HTML 走同进程静态交接，不塞 Intent extra：
         * 模型生成的单页动辄几十上百 KB，binder 事务上限约 1MB，超了就是 TransactionTooLargeException。
         */
        private var pendingHtml: String? = null
        /** 聊天里点文档附件：页图列表走静态交接（base64 太大，不能塞 Intent）。 */
        private var pendingAttPages: com.example.myai.data.Attachment? = null

        fun preview(context: android.content.Context, html: String) {
            pendingHtml = html
            val intent = Intent(context, BrowserActivity::class.java).putExtra("preview", true)
            // 从全屏代码窗口（Dialog 上下文）点进来时不是 Activity，得自己起任务栈。
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }

        /** 用浏览附件的展示页打开一份已转好页图的文档附件（聊天气泡/待发附件条点击）。 */
        fun previewPages(context: android.content.Context, att: com.example.myai.data.Attachment) {
            if (att.pageImages.isEmpty()) return
            pendingAttPages = att
            val intent = Intent(context, BrowserActivity::class.java).putExtra("pagesPreview", true)
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }

        /** 表格附件（xlsx/xls）预览：文字 + 内嵌图片（图表以文字摘要呈现，和模型看到的一致）。 */
        private var pendingAttSheet: com.example.myai.data.Attachment? = null

        fun previewSheet(context: android.content.Context, att: com.example.myai.data.Attachment) {
            pendingAttSheet = att
            val intent = Intent(context, BrowserActivity::class.java).putExtra("sheetPreview", true)
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handoff = intent.getBooleanExtra("handoff", false)
        handoffUrl = intent.getStringExtra("handoffUrl").orEmpty()
        preview = intent.getBooleanExtra("preview", false)
        val previewContent = pendingHtml.orEmpty()
        pendingHtml = null
        if (preview && previewContent.isBlank()) preview = false
        @Suppress("DEPRECATION")
        docUri = intent.getParcelableExtra("docUri")
        docName = intent.getStringExtra("docName").orEmpty()
        docView = docUri != null
        // 聊天附件点开：页图已经从附件里读到了，直接展示，不再按路径重新排版。
        val handedPages = pendingAttPages
        pendingAttPages = null
        pagesPreview = intent.getBooleanExtra("pagesPreview", false) && handedPages != null
        if (pagesPreview) {
            previewAttachment = handedPages
            previewPages = handedPages!!.pageImages
            docName = handedPages.fileName
        }
        val handedSheet = pendingAttSheet
        pendingAttSheet = null
        sheetPreview = intent.getBooleanExtra("sheetPreview", false) && handedSheet != null
        if (sheetPreview) {
            sheetName = handedSheet!!.fileName
            sheetText = handedSheet.extractedText.orEmpty()
            sheetImages = handedSheet.inlineImages
            docName = handedSheet.fileName
        }
        // 浏览附件和预览一样是本地内容：不联网、不写缓存、不拦广告。
        if (docView || pagesPreview || sheetPreview) preview = true
        enableEdgeToEdge()
        com.example.myai.data.Store.init(this)
        com.example.myai.util.ThemeHelper.apply()
        b = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(b.root)
        // 强制为状态栏与导航栏（三大金刚键）留出位置：内容按系统栏 insets 内边距，网页不压到系统栏。
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        // 进入浏览器时不自动弹键盘（地址栏不抢占焦点）
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        b.web.requestFocus()

        b.toolbar.title = "浏览器"
        b.toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        b.toolbar.setNavigationOnClickListener { goBackOrFinish() }
        if (!handoff && !docView && !pagesPreview && !sheetPreview) {
            b.toolbar.inflateMenu(R.menu.menu_browser)
            b.toolbar.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.menu_send_model1_text -> { grabAndReturn(compress = false, withLinks = false); true }
                    R.id.menu_send_model1_links -> { grabAndReturn(compress = false, withLinks = true); true }
                    R.id.menu_send_model2_text -> { grabAndReturn(compress = true, withLinks = false); true }
                    R.id.menu_send_model2_links -> { grabAndReturn(compress = true, withLinks = true); true }
                    R.id.menu_browse_attach -> { openDocPicker(); true }
                    R.id.menu_scan -> { scanLauncher.launch(ScanActivity.intent(this)); true }
                    R.id.menu_browser_history -> {
                        historyLauncher.launch(Intent(this, BrowserHistoryActivity::class.java))
                        true
                    }
                    R.id.menu_browser_settings -> {
                        startActivity(android.content.Intent(this, BrowserSettingsActivity::class.java))
                        true
                    }
                    else -> false
                }
            }
        }

        if (preview) {
            // 预览没有「地址」可看：收掉搜索/网址那套控件，只留字号/缩放和送给模型的菜单。
            if (docView || pagesPreview) {
                b.toolbar.title = "浏览器 · 浏览附件"
                b.toolbar.subtitle = if (pagesPreview) "$docName · 发给模型的 ${previewPages.size} 页图"
                else "本机读 $docName（不联网、不落盘）"
            } else if (sheetPreview) {
                b.toolbar.title = "浏览器 · 浏览附件"
                b.toolbar.subtitle = "$docName · 表格文字与内嵌图片"
            } else {
                b.toolbar.title = "浏览器 · 预览生成的网页"
                b.toolbar.subtitle = "模型写的本地页面（会跑 JS），不写缓存"
            }
            b.rowAddr.visibility = View.GONE
            b.spEngine.visibility = View.GONE
        }

        // 设置页里配的 UA / 缩放 / 字号，在这里统一落到 WebView
        com.example.myai.data.BrowserSettings.init(this)
        fontZoom = com.example.myai.data.BrowserSettings.fontZoom
        pageZoomPct = com.example.myai.data.BrowserSettings.pageZoom
        val overrideUa = intent?.getStringExtra("overrideUserAgent").orEmpty()
        appliedUa = if (overrideUa.isNotBlank()) overrideUa else com.example.myai.data.BrowserSettings.userAgent

        with(b.web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            textZoom = fontZoom
            userAgentString = appliedUa.ifBlank { null }
            // 预览是本地内容：关掉缓存，模型生成的网页打开多次也不往磁盘堆东西。
            if (preview) cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            if (docView || pagesPreview) {
                // 逐页图要按手机屏宽铺满：wide viewport 会把本地页当桌面站缩到一角，缩放按钮也就跟着失真。
                useWideViewPort = false
                loadWithOverviewMode = false
            }
        }
        android.webkit.CookieManager.getInstance().setAcceptCookie(true)
        android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(b.web, true)
        b.tvFont.text = "$fontZoom%"
        b.tvZoom.text = "$pageZoomPct%"
        b.web.webViewClient = object : WebViewClient() {
            // 只放行 http/https 在 WebView 内加载；其它 scheme（含可能的下载/外部跳转）一律拦下。
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val u = req.url?.toString() ?: return true
                return !(u.startsWith("http://") || u.startsWith("https://"))
            }
            // 拦截常见广告/追踪子资源，减少干扰（交回登录页时也更干净）。预览的是本地生成页，不拦，免得模型写的页面被误伤。
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): android.webkit.WebResourceResponse? {
                // 浏览附件的逐页图只在本机私有域名下给出（图全在内存），别的需求一律 404，文档不会外发。
                if ((docView || pagesPreview) && req.url.host == DOC_HOST) return docPage(req.url.path)
                if (!preview && !req.isForMainFrame && com.example.myai.net.AdBlock.isAd(req.url.toString()))
                    return com.example.myai.net.AdBlock.emptyResponse()
                return null
            }
            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                lastMainFrameFailed = false
                resetLoading()
            }
            // 主文档加载失败时进度条往往停在半路，不收尾就会一直转圈让人以为还在加载。
            override fun onReceivedError(view: WebView, req: WebResourceRequest, err: android.webkit.WebResourceError) {
                if (req.isForMainFrame) {
                    lastMainFrameFailed = true
                    hideLoading()
                    android.widget.Toast.makeText(
                        this@BrowserActivity, "页面加载失败：${err.description}", android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
            override fun onPageFinished(view: WebView, url: String?) {
                hideLoading()
                if (!preview && b.etAddr.text.isNullOrEmpty()) b.etAddr.setText(url ?: "")
                // 正常浏览的 http/https 页面记入浏览历史；预览生成的 HTML、浏览附件、登录交回页都不记。
                if (!preview && !handoff && !docView && !pagesPreview && !sheetPreview && !lastMainFrameFailed) {
                    val pageUrl = url?.trim().orEmpty()
                    if (pageUrl.startsWith("http://", true) || pageUrl.startsWith("https://", true)) {
                        com.example.myai.data.BrowserHistoryStore.record(
                            this@BrowserActivity,
                            pageUrl,
                            view.title?.takeIf { it.isNotBlank() } ?: b.web.title
                        )
                    }
                }
                // 导航/重载会清掉注入的 CSS，故在新页面落地后重放当前缩放。
                if (pageZoomPct != 100) applyPageZoom()
                // 预览本地生成页时禁掉横向溢出：手指斜一点上下滑，页面不会跟着左右飘。
                // （代价：比屏幕宽很多的固定宽度页面会被裁掉右边，可以双指缩放看全）
                if (preview) {
                    view.evaluateJavascript(
                        "(function(){if(document.getElementById('myai-nohscroll'))return;" +
                            "var s=document.createElement('style');s.id='myai-nohscroll';" +
                            "s.textContent='html,body{overflow-x:hidden!important}';" +
                            "(document.head||document.documentElement).appendChild(s);})()",
                        null
                    )
                }
            }
        }
        // 加载进度反馈：顶部细条按真实百分比走，右上角小圈表示还没停。
        b.web.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (newProgress >= 100) hideLoading() else showLoading(newProgress)
            }
        }
        // 故意不设置 DownloadListener —— 本浏览器不提供下载能力。

        if (!handoff && !preview) {
            b.spEngine.adapter = android.widget.ArrayAdapter(
                this, android.R.layout.simple_spinner_dropdown_item, engines.map { it.first }
            )
            // 记住上次选择的搜索引擎（越界回退到 0=必应）。
            engineIdx = com.example.myai.data.Store.config.browserEngine.coerceIn(0, engines.size - 1)
            b.spEngine.setSelection(engineIdx)
            b.spEngine.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                    // 初始回调 pos==engineIdx，不重复加载；用户真正切换时才跳到对应引擎主页。
                    if (pos == engineIdx) return
                    engineIdx = pos
                    com.example.myai.data.Store.config.browserEngine = pos
                    com.example.myai.data.Store.saveConfig()
                    val home = homeFor(engines[engineIdx].second)
                    b.etAddr.setText(home)
                    b.web.loadUrl(home)
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        }

        b.btnGo.setOnClickListener { navigate(b.etAddr.text?.toString().orEmpty()) }
        b.etAddr.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_SEARCH) {
                navigate(b.etAddr.text?.toString().orEmpty()); hideKeyboard(); true
            } else false
        }
        b.btnFontMinus.setOnClickListener { setFontZoom(fontZoom - 10) }
        b.btnFontPlus.setOnClickListener { setFontZoom(fontZoom + 10) }
        b.btnZoomOut.setOnClickListener { setPageZoom(pageZoomPct - 25) }
        b.btnZoomIn.setOnClickListener { setPageZoom(pageZoomPct + 25) }

        if (handoff) {
            b.toolbar.title = "浏览器 · 需要你操作"
            b.toolbar.subtitle = "完成登录/验证后点「完成并交回模型」"
            b.rowControls.visibility = android.view.View.GONE
            b.handoffBar.visibility = android.view.View.VISIBLE
            b.btnHandoffDone.setOnClickListener { handoffDone() }
            b.btnHandoffCancel.setOnClickListener { handoffCancel("用户已取消，未完成验证/登录") }
            b.etAddr.setText(handoffUrl)
            b.web.loadUrl(handoffUrl)
        } else if (docView) {
            val u = docUri
            if (u == null) finish() else renderDoc(u)
        } else if (pagesPreview) {
            // 聊天里点文档附件：页图已生成好，直接复用浏览附件的逐页展示页（含「第 N 页」小标）。
            showAttachmentPagesOrRefresh()
        } else if (sheetPreview) {
            showAttachmentSheet()
        } else if (preview) {
            // 直接喂 HTML 文本：base URL 传 null → 页面没有可落盘的来源，配合 LOAD_NO_CACHE 不往缓存堆东西。
            b.web.loadDataWithBaseURL(null, previewContent, "text/html", "utf-8", null)
        } else {
            // 从 AI 气泡点开的链接：直接加载该网址；否则进当前引擎主页。
            val startUrl = intent.getStringExtra("startUrl").orEmpty()
            if (startUrl.isNotBlank()) {
                b.etAddr.setText(startUrl)
                b.web.loadUrl(startUrl)
            } else {
                b.web.loadUrl(homeFor(engines[engineIdx].second))
            }
        }
    }

    /** 交回完成：抽取当前（已登录/已过验证）页面的正文与链接，回传给等待的抓取协程。 */
    private fun handoffDone() {
        b.web.evaluateJavascript(com.example.myai.net.WebCrawler.GRAB_JS) { raw ->
            val inner = decodeJsString(raw)
            val obj = try {
                org.json.JSONObject(inner)
            } catch (_: Exception) {
                org.json.JSONObject().put("text", inner)
            }
            // 交回的常常就是结果页：链接必须走和技能链路同一套清洗，否则原样回传几十条引擎跳转壳。
            if (obj.has("links")) com.example.myai.net.WebCrawler.cleanPage(obj)
            obj.put("note", "用户已在浏览器中完成登录/验证，以下为处理后的页面内容，请据此继续回答。")
            runCatching { android.webkit.CookieManager.getInstance().flush() }
            handoffResolved = true
            com.example.myai.net.BrowserHandoff.complete(obj.toString())
            finish()
        }
    }

    private fun handoffCancel(reason: String) {
        handoffResolved = true
        com.example.myai.net.BrowserHandoff.cancel(reason)
        finish()
    }

    /**
     * 用「所有类型」起系统文件选择器，而不是只放 docx/pptx 的 MIME：
     * 不少 ROM 靠扩展名猜 mime，猜不出（报成 application/octet-stream）的文档会被过滤得看不见，
     * 反倒让人以为文件没了。挑错格式由 browsePicked 明说，不做静默兜底。
     */
    private fun openDocPicker() {
        runCatching { pickAttach.launch(arrayOf("*/*")) }
            .onFailure { toast("打不开系统文件选择器：${it.message ?: it.javaClass.simpleName}") }
    }

    private fun browsePicked(uri: Uri) {
        val name = displayName(uri)
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in BROWSE_EXT) {
            toast("浏览附件支持 ${BROWSE_EXT.joinToString("/") { ".$it" }}，你选的这个名字${if (ext.isEmpty()) "没有扩展名" else "是 .$ext"}")
            return
        }
        // 另起一个实例渲染：返回键能退回原来 browse 的页面，不用把浏览状态自己存一份再恢复。
        startActivity(Intent(this, BrowserActivity::class.java).putExtra("docUri", uri).putExtra("docName", name))
    }

    /**
     * 按扩展名分派本机读取：docx/pptx 排版出图、pdf 直接渲染出图、xls/xlsx 出表格文字；
     * 出不来也把数量、耗时、失败原因和过程日志原样贴在页面上——这个入口的存在意义就是让人亲眼看清支持到什么程度。
     */
    private fun renderDoc(uri: Uri) {
        val ext = docName.substringAfterLast('.', "").lowercase()
        // 开了「用电脑 LibreOffice 排版」：Office 四种格式先发往电脑，失败再退回下面各自的本机链路。
        if (com.example.myai.util.LoRemote.enabled(ext)) { renderRemote(uri, ext); return }
        when {
            ext == "pdf" -> renderPdf(uri)
            ext == "xls" || ext == "xlsx" -> renderSheets(uri, ext)
            ext == "ppt" -> renderPpt(uri)
            ext == "doc" -> renderDocOld(uri)
            ext == "pptx" || ext == "docx" -> renderOoxml(uri, ext)
            else -> renderPages(uri, ext)
        }
    }

    /**
     * 电脑 LibreOffice 排版：原始 doc/docx/ppt/pptx 字节发过去，那边排版完回传 PDF，本机再用 PDFBox 逐页出图。
     * 电脑关机、服务没起、超时、PDF 解不出来——任何一种失败都写进过程日志，然后退回原来的本机链路，
     * 不静默变成空白页（用户要求：要么真做对，要么明说）。
     */
    private fun renderRemote(uri: Uri, ext: String) = runRender("正在请电脑 LibreOffice 排版…") { dlog ->
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
        if (bytes.isEmpty()) {
            dlog.fatal = "读不到文件内容"
            dlog.finished.countDown()
            return@runRender
        }
        val t0 = System.currentTimeMillis()
        val (pdf, err) = com.example.myai.util.LoRemote.convert(bytes, docName)
        if (pdf != null) {
            val (pages, note) = com.example.myai.util.LoRemote.pages(this@BrowserActivity, pdf, DOC_MAX_PAGES)
            if (pages != null && pages.isNotEmpty()) {
                dlog.pages.addAll(pages.toSortedMap().values.map { it.copyOf() })
                dlog.docBytes = bytes.size.toLong()
                dlog.note = "电脑 LibreOffice 排版 ${dlog.pages.size} 页 · ${System.currentTimeMillis() - t0}ms" +
                    (note?.let { "，$it" } ?: "")
                dlog.finished.countDown()
                return@runRender
            }
            dlog.log("电脑排版回来的 PDF 画不出页图：${note ?: "空"}，退回本机排版")
        } else {
            dlog.log("电脑排版失败：$err，退回本机排版")
        }
        localInto(dlog, uri, ext)
    }

    /** 本机链路按扩展名分派，把页图填进同一个 dlog；远程失败时接着往下排，不重开一次渲染流程。 */
    private fun localInto(dlog: com.example.myai.util.DocRenderLog, uri: Uri, ext: String) {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
        when (ext) {
            "ppt" -> com.example.myai.util.PptHtml.render(this@BrowserActivity, bytes, DOC_MAX_PAGES, 200_000L, dlog)
            "doc" -> com.example.myai.util.DocHtml.render(this@BrowserActivity, bytes, DOC_MAX_PAGES, 200_000L, dlog)
            else -> nativeOfficeInto(dlog, bytes, uri, ext)
        }
    }

    /**
     * docx/pptx 的「浏览附件」：改走和聊天附件预览同一条原生 Canvas 链路（[DocxCanvasRenderer]/[PptxCanvasRenderer]）。
     * 原来这里用 WebView(pptxjs) 排版，它的表格不认 `gridSpan`/`hMerge`——合并单元格那行会多出一截空列、
     * 表头带和表体右边对不齐（实测 shapes.pptx 第 4 页）；原生渲染器按 gridCol 累加，实测对得上。
     * 只有原生整份排不出来（文件坏了/结构不认识）才退回网页排版；个别页排不出来时用网页版那几页按原页码补，不静默丢页。
     */
    private fun renderOoxml(uri: Uri, ext: String) = runRender("正在本机原生排版，可能要一两分钟…") { dlog ->
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
        if (bytes.isEmpty()) {
            dlog.fatal = "读不到文件内容"
            dlog.finished.countDown()
            return@runRender
        }
        nativeOfficeInto(dlog, bytes, uri, ext)
    }

    private fun nativeOfficeInto(
        dlog: com.example.myai.util.DocRenderLog, bytes: ByteArray, uri: Uri, ext: String
    ) {
        val nat: Triple<Map<Int, ByteArray>, Map<Int, String>, List<String>>? = runCatching {
            if (ext == "docx") {
                val x = com.example.myai.util.DocxCanvasRenderer.render(bytes, DOC_MAX_PAGES)
                Triple(x.pages, x.unsupported, x.notes)
            } else {
                val x = com.example.myai.util.PptxCanvasRenderer.render(bytes, DOC_MAX_PAGES)
                Triple(x.pages, x.unsupported, x.notes)
            }
        }.getOrNull()
        val pages = LinkedHashMap(nat?.first.orEmpty())
        nat?.third?.forEach { dlog.log(it) }
        if (pages.isEmpty()) {
            com.example.myai.util.DocRenderer.render(
                this@BrowserActivity, uri, ext, DOC_MAX_PAGES, if (ext == "docx") 200_000L else 150_000L, dlog
            )
            return
        }
        val missing = nat!!.second
        if (missing.isNotEmpty()) {
            val sub = com.example.myai.util.DocRenderLog()
            val ok = runCatching {
                com.example.myai.util.DocRenderer.render(this@BrowserActivity, uri, ext, DOC_MAX_PAGES, 150_000L, sub)
            }.getOrDefault(false)
            if (ok) missing.keys.forEach { i -> sub.pages.getOrNull(i)?.let { p -> pages[i] = p } }
            missing.forEach { (i, why) -> dlog.log("原生缺第 ${i + 1} 页：$why") }
        }
        dlog.pages.addAll(pages.toSortedMap().values.map { it.copyOf() })
        dlog.docBytes = bytes.size.toLong()
        dlog.note = "原生直渲 ${pages.size} 页" +
            if (missing.isNotEmpty()) "，${missing.size} 页由网页版补齐" else ""
        dlog.finished.countDown()
    }

    /** docx/pptx：DocRenderer 在 WebView 里排版，逐页回传 JPEG（图只在内存）。 */
    private fun renderPages(uri: Uri, ext: String) = runRender("正在本机排版，可能要一两分钟…") { dlog ->
        com.example.myai.util.DocRenderer.render(
            this@BrowserActivity, uri, ext, DOC_MAX_PAGES,
            if (ext == "docx") 200_000L else 150_000L, dlog
        )
        // docx 图表画不出来，但缓存数据能读出来：和发给模型的口径一致，预览里显示成文字。
        if (ext == "docx") {
            com.example.myai.util.AttachmentParser.docxChartText(this@BrowserActivity, uri)
                .first?.takeIf { it.isNotBlank() }?.let { dlog.log(it) }
        }
    }

    /** .ppt：HTML 由自研 [com.example.myai.util.PptHtml] 在 Kotlin 侧拼好，WebView 只负责逐页截图。 */
    private fun renderPpt(uri: Uri) = runRender("正在本机自绘排版 .ppt，可能要一两分钟…") { dlog ->
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
        if (bytes.isEmpty()) {
            dlog.fatal = "读不到文件内容"
            dlog.finished.countDown()
        } else {
            com.example.myai.util.PptHtml.render(this@BrowserActivity, bytes, DOC_MAX_PAGES, 200_000L, dlog)
        }
    }

    /** .doc：HTML 由自研 [com.example.myai.util.DocHtml] 在 Kotlin 侧拼好，WebView 只负责逐页截图。 */
    private fun renderDocOld(uri: Uri) = runRender("正在本机自绘排版 .doc，可能要一两分钟…") { dlog ->
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
        if (bytes.isEmpty()) {
            dlog.fatal = "读不到文件内容"
            dlog.finished.countDown()
        } else {
            com.example.myai.util.DocHtml.render(this@BrowserActivity, bytes, DOC_MAX_PAGES, 200_000L, dlog)
        }
    }

    private fun runRender(hint: String, work: suspend (com.example.myai.util.DocRenderLog) -> Unit) {
        b.toolbar.subtitle = hint
        // 本机排版是后台跑的，网页自己的 onProgressChanged 在这里根本不会动（页面还没内容可加载），
        // 所以那行进度条一直是空的——用户看到的「底下应该还有一行但看不见」就是这个。
        // 改成：开跑就显式亮出进度行 + 转圈，按「已出页数」往前推，出完再收起。
        b.pbLoad.progress = 2
        b.pbLoad.visibility = View.VISIBLE
        b.pbSpin.visibility = View.VISIBLE
        val dlog = com.example.myai.util.DocRenderLog()
        dlog.onStage = { s -> runOnUiThread { if (!isFinishing) b.toolbar.subtitle = s } }
        lifecycleScope.launch {
            val t0 = System.currentTimeMillis()
            // 渲染器要回主线程建视图并等 JS 回调，自己必须待在别的线程上，不然会把自己等死。
            val tick = launch {
                while (isActive) {
                    val done = synchronized(dlog.pages) { dlog.pages.size }
                    val pct = if (done > 0) (90).coerceAtMost(10 + done * 8) else 5
                    if (b.pbLoad.progress < pct) b.pbLoad.progress = pct
                    b.toolbar.subtitle = "$hint 已出 $done 页"
                    delay(300)
                }
            }
            withContext(Dispatchers.IO) { work(dlog) }
            tick.cancel()
            val ms = System.currentTimeMillis() - t0
            val pages = synchronized(dlog.pages) { ArrayList(dlog.pages) }
            val head = ArrayList<String>()
            head.add("$docName · ${pages.size} 页 · 用时 ${"%.1f".format(ms / 1000.0)} 秒 · 共 ${pages.sumOf { it.size.toLong() } / 1024}KB")
            dlog.fatal?.let { head.add("失败：$it") }
            dlog.note?.let { head.add("说明：$it") }
            if (pages.isEmpty()) head.add("一张图都没出，下面贴的是渲染过程：")
            synchronized(dlog.pageErrs) { dlog.pageErrs }.take(8).forEach { head.add("· $it") }
            synchronized(dlog.logs) { dlog.logs }.takeLast(14).forEach { head.add("- $it") }
            // 文档内图表摘要单独展开成多行，不跟普通日志挤在一行
            synchronized(dlog.logs) { dlog.logs }.filter { it.startsWith("【文档内") }
                .forEach { txt -> txt.lineSequence().forEach { head.add(it) } }
            android.util.Log.i(
                "MyAI", "浏览附件 $docName → ${pages.size} 页/${ms}ms fatal=${dlog.fatal} note=${dlog.note} errs=${synchronized(dlog.pageErrs) { dlog.pageErrs.take(3) }}"
            )
            if (isFinishing || isDestroyed) return@launch  // 中途退出了就别再碰已经 destroy 的 WebView
            hideLoading()
            showDocPages(head, pages)
        }
    }

    /**
     * PDF：逐页渲染成图就地看，引擎见 [com.example.myai.util.PdfPages]（系统 PdfRenderer 优先、PDFBox 兜底）。
     * 原来只用 PDFBox，遇到 LibreOffice/Word 那种带透明组和阴影的 PDF 会画成白框黑块，现在交给系统引擎。
     * 不受 base64 体积预算、也不落盘；每页压完立刻 recycle，几十页也只占一张图的堆。
     */
    private fun renderPdf(uri: Uri) {
        b.toolbar.subtitle = "正在本机把 PDF 排成逐页图片…"
        lifecycleScope.launch {
            val t0 = System.currentTimeMillis()
            var pages = sortedMapOf<Int, ByteArray>()
            var note: String? = null
            var fatal: String? = null
            withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("读不到文件内容")
                    val (p, n) = com.example.myai.util.PdfPages.render(applicationContext, bytes, DOC_MAX_PAGES) { done, total ->
                        if (done % 5 == 0) runOnUiThread { if (!isFinishing) b.toolbar.subtitle = "已排 $done/$total 页…" }
                    }
                    pages = p.toSortedMap(); note = n
                }.onFailure { fatal = it.message ?: it.javaClass.simpleName }
            }
            val ms = System.currentTimeMillis() - t0
            val list = pages.values.toList()
            val head = ArrayList<String>()
            head.add("$docName · ${list.size} 页 · 用时 ${"%.1f".format(ms / 1000.0)} 秒 · 共 ${list.sumOf { it.size.toLong() } / 1024}KB")
            fatal?.let { head.add("失败：$it") }
            note?.let { head.add("· $it") }
            if (list.isEmpty()) head.add("一页图都没出，下面贴的是过程记录：")
            android.util.Log.i("MyAI", "浏览附件 PDF $docName → ${list.size} 页/${ms}ms fatal=$fatal note=$note")
            if (isFinishing || isDestroyed) return@launch
            showDocPages(head, list)
        }
    }

    /**
     * xls/xlsx：SheetJS 在 WebView 里逐工作表出 CSV 文本，这里把 CSV 排成真表格。
     * 首行当表头；单元格里带逗号/换行的引号在 parseCsv 里已经还原，不会再错位。
     */
    private fun renderSheets(uri: Uri, ext: String) {
        b.toolbar.subtitle = "正在本机读表格文字…"
        lifecycleScope.launch {
            val dlog = com.example.myai.util.DocRenderLog()
            dlog.onStage = { s -> runOnUiThread { if (!isFinishing) b.toolbar.subtitle = s } }
            val t0 = System.currentTimeMillis()
            withContext(Dispatchers.IO) {
                com.example.myai.util.DocRenderer.render(this@BrowserActivity, uri, ext, 80, 90_000L, dlog)
            }
            val ms = System.currentTimeMillis() - t0
            val sheets = synchronized(dlog.texts) { ArrayList(dlog.texts) }
            // xlsx 额外把内嵌图片、图表文字摘要也拿出来，和聊天发给模型的内容一致（图片显示成图、图表显示成文字）。
            var richImages: List<com.example.myai.data.Attachment> = emptyList()
            var richChartText = ""
            if (ext == "xlsx") {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    if (bytes != null) {
                        val r = com.example.myai.util.XlsxRich.analyze(bytes, docName.removeSuffix(".xlsx"))
                        richImages = r.images
                        richChartText = r.chartText
                        if (r.notes.isNotEmpty()) dlog.log(r.notes.joinToString(" · "))
                    }
                }
            } else if (ext == "xls") {
                // 老 .xls：图片直接从 Workbook 流里扫；图表对象暂未解析（会作为说明显示）
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    if (bytes != null) {
                        val r = com.example.myai.util.XlsRich.analyze(bytes, docName.removeSuffix(".xls"))
                        richImages = r.images
                        if (r.notes.isNotEmpty()) dlog.log(r.notes.joinToString(" · "))
                        val emb = com.example.myai.util.AttachmentParser.embeddedSheetText(this@BrowserActivity, bytes)
                        if (emb.first != null) dlog.log(emb.first!!)
                    }
                }
            }
            val head = ArrayList<String>()
            head.add("$docName · ${sheets.size} 个工作表 · 用时 ${"%.1f".format(ms / 1000.0)} 秒")
            dlog.fatal?.let { head.add("失败：$it") }
            dlog.note?.let { head.add("说明：$it") }
            if (richImages.isNotEmpty()) head.add("表格内图片 ${richImages.size} 张（模型也会收到同样的图片）")
            if (sheets.isEmpty()) head.add("一个工作表都没读出，下面贴的是过程记录：")
            synchronized(dlog.pageErrs) { dlog.pageErrs }.take(8).forEach { head.add("· $it") }
            synchronized(dlog.logs) { dlog.logs }.takeLast(10).forEach { head.add("- $it") }
            android.util.Log.i("MyAI", "浏览附件 $ext $docName → ${sheets.size} 表/${ms}ms fatal=${dlog.fatal}")
            if (isFinishing || isDestroyed) return@launch
            showDocSheets(head, sheets, richImages, richChartText)
        }
    }

    private fun showDocSheets(
        head: List<String>, sheets: List<String>,
        images: List<com.example.myai.data.Attachment> = emptyList(),
        chartText: String = ""
    ) {
        val blocks = sheets.mapIndexed { i, csv ->
            val rows = parseCsv(csv)
            val title = csv.lineSequence().firstOrNull().orEmpty().take(80)
            val table = if (rows.isEmpty()) "<div class=empty>（空表）</div>" else run {
                val body = rows.mapIndexed { r, cells ->
                    val tag = if (r == 0) "th" else "td"
                    "<tr>" + cells.joinToString("") { "<$tag>${esc(it)}</$tag>" } + "</tr>"
                }.joinToString("")
                "<table>$body</table>"
            }
            "<div class=sheet><div class=sheet-h>第 ${i + 1} 个工作表${if (title.isBlank()) "" else " · ${esc(title)}"}（${rows.size} 行）</div>$table</div>"
        }.joinToString("")
        val picBlocks = images.filter { !com.example.myai.util.XlsRich.isChartSnapshot(it) }.joinToString("") { a ->
            val b64 = a.base64.orEmpty()
            if (b64.isEmpty()) "" else "<div class=sheet><div class=sheet-h>${esc(a.fileName)}</div>" +
                "<img class=pic src=\"data:${a.mediaType ?: "image/jpeg"};base64,$b64\"></div>"
        }
        val chartSnaps = images.count { com.example.myai.util.XlsRich.isChartSnapshot(it) }
        val chartSnapNote = if (chartSnaps == 0) "" else
            "<div class=sheet><div class=sheet-h>图表快照 $chartSnaps 张</div>" +
                "<pre class=chart>表格里的图表已作为图片发给模型；按你的设定，预览里只列文字说明、不显示图片。" +
                "（图表数值不在单元格里，本机无法还原成数据表。）</pre></div>"
        val chartBlock = if (chartText.isBlank()) "" else
            "<div class=sheet><div class=sheet-h>表格内图表（文字数据，模型看到的也是这些）</div>" +
                "<pre class=chart>${esc(chartText)}</pre></div>"
        val html = "<!doctype html><meta charset=utf-8>" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<style>body{margin:0;padding:8px;background:#e9eaec;font:14px/1.5 sans-serif;color:#202124}" +
            "#h{background:#fff;border:1px solid #dadce0;border-radius:8px;padding:10px 12px;margin-bottom:10px;word-break:break-all}" +
            ".sheet{background:#fff;border:1px solid #dadce0;border-radius:8px;padding:8px;margin-bottom:10px;overflow-x:auto}" +
            ".sheet-h{font-weight:600;margin-bottom:6px;word-break:break-all}" +
            ".empty{color:#80868b}" +
            "img.pic{display:block;width:100%;margin-top:6px}" +
            "pre.chart{white-space:pre-wrap;word-break:break-all;font:12px/1.6 monospace;margin:0}" +
            "table{border-collapse:collapse;font-size:13px}" +
            "th,td{border:1px solid #dadce0;padding:4px 8px;text-align:left;white-space:pre-wrap;max-width:280px}" +
            "th{background:#f1f3f4}</style>" +
            "<div id=h>" + head.joinToString("<br>") { esc(it) } + "</div>" + blocks + chartBlock + chartSnapNote + picBlocks
        b.web.loadDataWithBaseURL("https://$DOC_HOST/", html, "text/html", "utf-8", null)
    }

    /** 表格附件预览（聊天里点进来）：文字部分按工作表排成表格，图表是文字摘要，内嵌图片直接显示。 */
    private fun showAttachmentSheet() {
        val idx = sheetText.indexOf("【表格内图表")
        val tablePart = if (idx >= 0) sheetText.substring(0, idx).trim() else sheetText.trim()
        val chartPart = if (idx >= 0) sheetText.substring(idx).trim() else ""
        val blocks = StringBuilder()
        var title = ""
        var rows = ArrayList<List<String>>()
        fun flush() {
            if (title.isBlank() && rows.isEmpty()) return
            val table = if (rows.isEmpty()) "<div class=empty>（空表）</div>" else run {
                val body = rows.mapIndexed { r, cells ->
                    val tag = if (r == 0) "th" else "td"
                    "<tr>" + cells.joinToString("") { "<$tag>${esc(it)}</$tag>" } + "</tr>"
                }.joinToString("")
                "<table>$body</table>"
            }
            blocks.append("<div class=sheet><div class=sheet-h>${esc(title)}（${rows.size} 行）</div>$table</div>")
            title = ""
            rows = ArrayList()
        }
        for (line in tablePart.lineSequence()) {
            if (line.startsWith("【工作表")) {
                flush()
                title = line
            } else if (line.isNotEmpty()) {
                rows.add(line.split('\t').map { it })
            }
        }
        flush()
        if (blocks.isEmpty()) blocks.append("<div class=sheet><div class=empty>（这张表没有单元格文字）</div></div>")
        val chartBlock = if (chartPart.isBlank()) "" else
            "<div class=sheet><div class=sheet-h>表格内图表（文字数据，模型看到的也是这些）</div>" +
                "<pre class=chart>${esc(chartPart)}</pre></div>"
        val picBlocks = sheetImages.filter { !com.example.myai.util.XlsRich.isChartSnapshot(it) }.joinToString("") { a ->
            val b64 = a.base64.orEmpty()
            if (b64.isEmpty()) "" else "<div class=sheet><div class=sheet-h>${esc(a.fileName)}</div>" +
                "<img class=pic src=\"data:${a.mediaType ?: "image/jpeg"};base64,$b64\"></div>"
        }
        val snapCount = sheetImages.count { com.example.myai.util.XlsRich.isChartSnapshot(it) }
        val snapNote = if (snapCount == 0) "" else
            "<div class=sheet><div class=sheet-h>图表快照 $snapCount 张</div>" +
                "<pre class=chart>图表已作为图片发给模型；预览里只列文字说明、不显示图片。</pre></div>"
        val head = ArrayList<String>()
        head.add("$sheetName · ${sheetImages.size} 张内嵌图片 · 内容与发给模型的一致")
        val html = "<!doctype html><meta charset=utf-8>" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<style>body{margin:0;padding:8px;background:#e9eaec;font:14px/1.5 sans-serif;color:#202124}" +
            "#h{background:#fff;border:1px solid #dadce0;border-radius:8px;padding:10px 12px;margin-bottom:10px;word-break:break-all}" +
            ".sheet{background:#fff;border:1px solid #dadce0;border-radius:8px;padding:8px;margin-bottom:10px;overflow-x:auto}" +
            ".sheet-h{font-weight:600;margin-bottom:6px;word-break:break-all}" +
            ".empty{color:#80868b}" +
            "img.pic{display:block;width:100%;margin-top:6px}" +
            "pre.chart{white-space:pre-wrap;word-break:break-all;font:12px/1.6 monospace;margin:0}" +
            "table{border-collapse:collapse;font-size:13px}" +
            "th,td{border:1px solid #dadce0;padding:4px 8px;text-align:left;white-space:pre-wrap;max-width:280px}" +
            "th{background:#f1f3f4}</style>" +
            "<div id=h>" + head.joinToString("<br>") { esc(it) } + "</div>" + blocks + chartBlock + snapNote + picBlocks
        b.web.loadDataWithBaseURL("https://$DOC_HOST/", html, "text/html", "utf-8", null)
    }

    /** 简易 CSV 扫描：引号包起的字段里允许逗号与换行，连续两个引号算一个字面引号。 */
    private fun parseCsv(src: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        val row = ArrayList<String>()
        val fld = StringBuilder()
        var quoted = false
        var i = 0
        while (i < src.length) {
            val c = src[i]
            when {
                quoted && c == '"' ->
                    if (i + 1 < src.length && src[i + 1] == '"') { fld.append('"'); i++ } else quoted = false
                !quoted && c == '"' -> quoted = true
                !quoted && c == ',' -> { row.add(fld.toString()); fld.setLength(0) }
                !quoted && (c == '\n' || c == '\r') -> {
                    if (c == '\n') { row.add(fld.toString()); fld.setLength(0); rows.add(ArrayList(row)); row.clear() }
                }
                c != '\r' -> fld.append(c)
            }
            i++
        }
        if (fld.isNotEmpty() || row.isNotEmpty()) { row.add(fld.toString()); rows.add(row) }
        return rows.filter { r -> r.any { it.isNotBlank() } }
    }

    private fun showDocPages(head: List<String>, pages: List<ByteArray>) {
        docPages.clear()
        docPages.addAll(pages)
        previewPages = emptyList()
        previewPageBytes.clear()
        renderPages(head, pages.size)
    }

    /** 聊天里点文档附件：页图已在附件里，按页序提供字节（首次访问才解码 base64），展示页与浏览附件完全一致。 */
    private fun showAttachmentPagesOrRefresh() {
        val att = previewAttachment
        val ext = att?.fileName?.substringAfterLast('.', "")?.lowercase()
        val currentVersion = when (ext) {
            "ppt" -> com.example.myai.util.AttachmentParser.PPT_RENDER_VERSION
            "doc" -> com.example.myai.util.AttachmentParser.DOC_RENDER_VERSION
            "docx", "pptx" -> com.example.myai.util.AttachmentParser.OOXML_RENDER_VERSION
            else -> att?.renderVersion ?: 0
        }
        val stale = att != null && ext in setOf("ppt", "doc", "docx", "pptx") && att.renderVersion < currentVersion
        if (att == null || !stale) {
            showAttachmentPages(docName, previewPages, att?.extractedText.orEmpty())
            return
        }
        val source = att.originUri?.let(Uri::parse)
        if (source == null) {
            toast("这是旧版 ${ext?.uppercase()} 页图，请重新选择原文件以刷新")
            showAttachmentPages(docName, previewPages, att.extractedText.orEmpty())
            return
        }
        b.toolbar.subtitle = "正在刷新 ${ext?.uppercase()} 页图…"
        b.pbLoad.visibility = View.VISIBLE
        b.pbSpin.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                com.example.myai.util.AttachmentParser.parse(this@BrowserActivity, source, true)
            }
            if (isFinishing || isDestroyed) return@launch
            hideLoading()
            val fresh = result.attachment
            if (fresh != null && fresh.pageImages.isNotEmpty()) {
                val oldPaths = att.pageImages.mapNotNull { it.sourcePath }
                att.pageImages = fresh.pageImages
                att.renderVersion = currentVersion
                att.extractedText = fresh.extractedText
                previewPages = fresh.pageImages
                previewPageBytes.clear()
                docName = att.fileName
                oldPaths.forEach { runCatching { java.io.File(it).delete() } }
                com.example.myai.data.Store.saveSessions()
                b.toolbar.subtitle = "$docName · 发给模型的 ${previewPages.size} 页图"
                showAttachmentPages(docName, previewPages, att.extractedText.orEmpty())
            } else {
                toast("旧页图刷新失败：${result.warning ?: "请重新选择原文件"}")
                showAttachmentPages(docName, previewPages, att.extractedText.orEmpty())
            }
        }
    }

    private fun showAttachmentPages(name: String, atts: List<com.example.myai.data.Attachment>, extraText: String = "") {
        docPages.clear()
        previewPages = atts
        previewPageBytes.clear()
        val head = ArrayList<String>()
        head.add("$name · ${atts.size} 页")
        head.add("这些就是模型看到的图片（不联网、不落盘）")
        if (extraText.isNotBlank()) extraText.lineSequence().forEach { head.add(it) }
        renderPages(head, atts.size)
    }

    private fun renderPages(head: List<String>, count: Int) {
        // 每页左上角钉一个「第 N 页」小标：一次出几十页，没标号根本说不清哪页有问题（用户 2026-11-28 要求）。
        val imgs = (1..count).joinToString("") {
            "<div class=pg><span class=pn>第 $it 页</span><img src=\"/p$it.jpg\"></div>"
        }
        val html = "<!doctype html><meta charset=utf-8>" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<style>body{margin:0;padding:8px;background:#e9eaec;font:14px/1.6 sans-serif;color:#202124}" +
            "#h{background:#fff;border:1px solid #dadce0;border-radius:8px;padding:10px 12px;margin-bottom:10px;word-break:break-all}" +
            ".pg{position:relative}" +
            // 贴死左上角、压到很淡：原来留 6px 边距+六成黑底，正好盖住页面左上角的标题（用户 2026-12-02 要求）。
            ".pn{position:absolute;left:0;top:0;z-index:2;background:rgba(32,33,36,.35);color:#fff;" +
            "font-size:11px;line-height:1;padding:2px 5px;border-radius:0 0 4px 0;" +
            "text-shadow:0 0 2px rgba(0,0,0,.55);pointer-events:none}" +
            "img{display:block;width:100%;background:#fff;border:1px solid #dadce0;margin-bottom:10px}</style>" +
            "<div id=h>" + head.joinToString("<br>") { esc(it) } + "</div>" + imgs
        // base URL 用私有域名：页面里的 /pN.jpg 才会命中上面那条拦截，别的一律走不到网络。
        b.web.loadDataWithBaseURL("https://$DOC_HOST/", html, "text/html", "utf-8", null)
    }

    /** 只认 /pN.jpg 这一个形状，按序号取内存里的原始 JPEG。 */
    private fun docPage(path: String?): android.webkit.WebResourceResponse {
        val n = path?.trimStart('/')?.removePrefix("p")?.removeSuffix(".jpg")?.toIntOrNull() ?: 0
        val bytes = docPages.getOrNull(n - 1) ?: pageBytesOf(n)
        return if (bytes == null) {
            android.webkit.WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                .apply { setStatusCodeAndReasonPhrase(404, "Not Found") }
        } else {
            android.webkit.WebResourceResponse("image/jpeg", null, ByteArrayInputStream(bytes))
                .apply { setResponseHeaders(mapOf("Cache-Control" to "no-store")) }
        }
    }

    /** 聊天附件路线：按需把第 n 页的 base64/本地文件解成字节并缓存，避免开页时一次性解码几十页。 */
    private fun pageBytesOf(n: Int): ByteArray? {
        if (n <= 0) return null
        previewPageBytes[n]?.let { return it }
        val att = previewPages.getOrNull(n - 1) ?: return null
        val bytes = run {
            val p = att.sourcePath
            if (p != null) {
                val f = java.io.File(p)
                if (f.isFile) runCatching { f.readBytes() }.getOrNull() else null
            } else if (!att.base64.isNullOrEmpty()) {
                runCatching { android.util.Base64.decode(att.base64, android.util.Base64.DEFAULT) }.getOrNull()
            } else null
        } ?: return null
        previewPageBytes[n] = bytes
        return bytes
    }

    private fun esc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** 文件选择器给的 content:// 地址不带可读名字，得从 provider 查 DISPLAY_NAME。 */
    private fun displayName(uri: Uri): String {
        val fromMeta = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        return fromMeta?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment.orEmpty().substringAfterLast('/').ifBlank { "选中的文档" }
    }

    private fun toast(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
    }

    /** 搜索前缀对应的引擎首页（直接加载搜索引擎主页，用户可在页内搜索/或回到地址栏输入）。 */
    private fun homeFor(searchPrefix: String): String = when {
        searchPrefix.contains("bing.com") -> "https://www.bing.com"
        searchPrefix.contains("baidu.com") -> "https://www.baidu.com"
        searchPrefix.contains("sogou.com") -> "https://www.sogou.com"
        else -> "https://www.bing.com"
    }

    private fun setFontZoom(z: Int) {
        fontZoom = z.coerceIn(50, 300)
        b.web.settings.textZoom = fontZoom
        b.tvFont.text = "$fontZoom%"
    }

    /** 页面整体缩放：25%–300%，步长 25%。公开 WebView API 无可编程缩放百分比，
     *  改用 Chromium WebView 支持的 CSS `zoom`（会重排整页），并在每次加载后重放当前值。 */
    private fun setPageZoom(pct: Int) {
        pageZoomPct = pct.coerceIn(25, 300)
        b.tvZoom.text = "$pageZoomPct%"
        applyPageZoom()
    }

    private fun applyPageZoom() {
        val z = (pageZoomPct / 100.0).toString()
        val js = "(function(){try{var d=document.documentElement;if(d)d.style.setProperty('zoom','$z','important');" +
            "if(document.body)document.body.style.removeProperty('zoom');}catch(e){}})();"
        b.web.evaluateJavascript(js, null)
    }

    private fun navigate(raw: String) {
        val t = raw.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.none { it.isWhitespace() } && Regex("^[\\w.-]+\\.[a-z]{2,}(/\\S*)?$", RegexOption.IGNORE_CASE).matches(t) -> "https://$t"
            else -> engines[engineIdx].second + URLEncoder.encode(t, "UTF-8")
        }
        b.etAddr.setText(url)
        // 立刻亮起进度：DNS/多级跳转阶段 onPageStarted 可能延后几百毫秒，不提前显示就像点了没反应。
        resetLoading()
        b.web.loadUrl(url)
    }

    /**
     * 取当前页正文回传输入框。withLinks=true 时另附页面上的链接清单。
     * 链接复用技能那套过滤（丢搜索引擎自身导航/自指链接、去重、上限 30），但不删跟踪参数、不改写地址。
     */
    private fun grabAndReturn(compress: Boolean, withLinks: Boolean) {
        val url = b.web.url ?: ""
        val title = (b.web.title ?: "").ifBlank { url }
        b.web.evaluateJavascript(
            "(function(){return (document.body && document.body.innerText) ? document.body.innerText : '';})()"
        ) { raw ->
            val text = decodeJsString(raw)
            if (!withLinks) {
                sendBack(title, url, text, "", compress)
                return@evaluateJavascript
            }
            b.web.evaluateJavascript(com.example.myai.net.WebCrawler.GRAB_JS) { lraw ->
                val page = try {
                    org.json.JSONObject(decodeJsString(lraw))
                } catch (_: Exception) {
                    null
                }
                val kept = if (page == null) org.json.JSONArray() else {
                    if (page.optString("url").isBlank()) page.put("url", url)
                    com.example.myai.net.WebCrawler.cleanPage(page)
                }
                val ls = (0 until kept.length()).map { i ->
                    val o = kept.getJSONObject(i)
                    o.getString("t") + " → " + o.getString("h")
                }
                sendBack(title, url, text, if (ls.isEmpty()) "" else "页面链接：\n" + ls.joinToString("\n"), compress)
            }
        }
    }

    private fun sendBack(title: String, url: String, text: String, links: String, compress: Boolean) {
        val data = Intent()
            .putExtra("title", title)
            .putExtra("url", url)
            .putExtra("text", text)
            .putExtra("links", links)
            .putExtra("compress", compress)
        setResult(RESULT_OK, data)
        finish()
    }

    /** evaluateJavascript 回调是 JSON 字面量字符串，需 JSON 解码还原真实文本。 */
    private fun decodeJsString(raw: String?): String {
        if (raw.isNullOrEmpty() || raw == "null") return ""
        return try {
            org.json.JSONObject("{\"v\":$raw}").getString("v")
        } catch (_: Exception) {
            raw.trim('"')
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(b.etAddr.windowToken, 0)
    }

    /** 收起进度条的延迟任务：让细条先补满再消失，比直接隐藏更能说明「加载完了」。 */
    private val hideBar = Runnable { b.pbLoad.visibility = View.GONE }

    private fun showLoading(progress: Int) {
        b.pbLoad.removeCallbacks(hideBar)
        b.pbSpin.visibility = View.VISIBLE
        b.pbLoad.visibility = View.VISIBLE
        if (b.pbLoad.progress < progress) b.pbLoad.progress = progress
    }

    private fun resetLoading() {
        b.pbLoad.removeCallbacks(hideBar)
        b.pbLoad.progress = 0
        showLoading(2)
    }

    private fun hideLoading() {
        b.pbSpin.visibility = View.GONE
        b.pbLoad.progress = 100
        b.pbLoad.postDelayed(hideBar, 260)
    }

    private fun goBackOrFinish() {
        if (b.web.canGoBack()) b.web.goBack() else finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        goBackOrFinish()
    }

    override fun onResume() {
        super.onResume()
        if (::b.isInitialized) applyBrowserSettings()
    }

    /**
     * 把设置页里存的值应用到当前 WebView。
     * UA 变了必须重载一次才对当前页生效，缩放/字号可以当场就改。
     */
    private fun applyBrowserSettings() {
        val ua = com.example.myai.data.BrowserSettings.userAgent
        val pagePct = com.example.myai.data.BrowserSettings.pageZoom
        val fontPct = com.example.myai.data.BrowserSettings.fontZoom
        val uaChanged = ua != appliedUa
        appliedUa = ua

        runCatching { b.web.settings.userAgentString = ua.ifBlank { null } }
        b.web.settings.textZoom = fontPct
        fontZoom = fontPct
        b.tvFont.text = "$fontPct%"
        if (pagePct != pageZoomPct) {
            pageZoomPct = pagePct
            b.tvZoom.text = "$pagePct%"
        }
        applyPageZoom()
        if (uaChanged) runCatching { b.web.reload() }
    }

    override fun onDestroy() {
        if (handoff && !handoffResolved)
            com.example.myai.net.BrowserHandoff.cancel("用户关闭了浏览器，未完成验证/登录")
        docPages.clear()  // 逐页图只在内存里，退出就还回去（几十页能占十几 MB）
        b.web.destroy()
        super.onDestroy()
    }
}
