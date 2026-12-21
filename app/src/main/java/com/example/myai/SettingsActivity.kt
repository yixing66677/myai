package com.example.myai

import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.myai.data.ModelConfig
import com.example.myai.data.Store
import com.example.myai.net.ApiGateway
import com.example.myai.net.Cloudflared
import com.example.myai.databinding.ActivitySettingsBinding
import com.example.myai.databinding.ItemModelBinding
import com.example.myai.util.VendorGuide
import com.google.android.material.tabs.TabLayout

/**
 * 模型与设置页（对应 PC 版右侧面板）：
 *   “模型配置”页签 —— 已保存模型列表 + 编辑/新增表单；
 *   “全局设置”页签 —— 系统提示词 + HTTP 代理。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var b: ActivitySettingsBinding
    private lateinit var modelAdapter: ModelAdapter

    /** 上下文档位（与 PC 版一致），前 3 档联动数值框，第 4 档自定义。 */
    private val tierLabels = arrayOf("200K", "400K", "1M", "自定义")
    private val tierValues = intArrayOf(200000, 400000, 1000000)

    /** 思考强度：界面文案 → 接口参数值（空串=关闭）。 */
    private val reasoningLabels = arrayOf("关闭", "最小", "低", "中", "高", "极高", "最大")
    private val reasoningWires = arrayOf("", "minimal", "low", "medium", "high", "xhigh", "max")

    private val videoResolutionOptions = arrayOf("480P", "720P", "1080P")
    private val audioSampleRateLabels = arrayOf("16000 Hz（推荐，识别够用）", "44100 Hz（音质更好，文件更大）")
    private val videoRatioOptions = arrayOf("adaptive", "16:9", "9:16", "1:1", "4:3", "3:4")

    /** 媒体接口类型：明确选一套请求格式，选「自动」才按地址猜（跟改造前完全一致）。 */
    private val mediaApiStyleLabels = arrayOf(
        "自动（按地址判断）", "DashScope 原生（阿里百炼）", "OpenAI 兼容（通用）", "SiliconFlow（硅基流动）"
    )
    private val mediaApiStyleValues = arrayOf("auto", "dashscope", "openai", "siliconflow")

    /** 非百炼接口发哪个尺寸字段。 */
    private val imageSizeFieldLabels = arrayOf(
        "自动（按接口类型）", "size（OpenAI 字段）", "image_size（硅基流动字段）",
        "aspect_ratio（只发比例）", "不发（用模型默认）"
    )
    private val imageSizeFieldValues = arrayOf("auto", "size", "image_size", "aspect_ratio", "none")

    /** 图片比例：选了就按长边 1024 换算成像素尺寸，塞进上面选的字段。 */
    private val imageRatioLabels = arrayOf(
        "不指定", "1:1 方图", "4:3 横图", "3:4 竖图", "16:9 宽屏", "9:16 竖屏", "3:2 横图", "2:3 竖图", "21:9 超宽"
    )
    private val imageRatioValues = arrayOf("", "1:1", "4:3", "3:4", "16:9", "9:16", "3:2", "2:3", "21:9")

    /** 图片比例换算表的界面提示（跟 MediaApi.ratioPixels 一一对应，改那边记得改这里）。 */
    private val ratioHint =
        "长边按 1024 换算：1:1=1024×1024、4:3=1024×768、3:4=768×1024、16:9=1024×576、9:16=576×1024、" +
            "3:2=960×640、2:3=640×960、21:9=1344×576。边长都是 64 的整数倍，主流模型都认；" +
            "上面手填的「图片尺寸」优先于这里，比例只决定像素，不会改写提示词。"

    /** 程序化回填表单时屏蔽 Spinner 联动，避免互相覆盖。 */
    private var filling = false

    /** 当前正在编辑的模型；非空=编辑该条（保存就地更新），空=新增（保存新建一条）。 */
    private var editingModel: ModelConfig? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        Store.init(this)

        ViewCompat.setOnApplyWindowInsetsListener(b.settingsRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        b.toolbar.setNavigationOnClickListener { finish() }
        setupSecretToggle()

        b.tabs.addTab(b.tabs.newTab().setText(R.string.tab_model))
        b.tabs.addTab(b.tabs.newTab().setText(R.string.tab_global))
        b.tabs.addTab(b.tabs.newTab().setText("高级功能"))
        b.tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                b.scrollModel.visibility = if (tab.position == 0) View.VISIBLE else View.GONE
                b.scrollGlobal.visibility = if (tab.position == 1) View.VISIBLE else View.GONE
                b.scrollAdvanced.visibility = if (tab.position == 2) View.VISIBLE else View.GONE
            }

            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        b.spnTier.adapter = simpleAdapter(tierLabels)
        b.spnTier.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (filling) return
                if (position < tierValues.size) b.etContextSize.setText(tierValues[position].toString())
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        b.spnReasoning.adapter = simpleAdapter(reasoningLabels)
        b.spnVideoResolution.adapter = simpleAdapter(videoResolutionOptions)
        b.spnVideoRatio.adapter = simpleAdapter(videoRatioOptions)
        b.spnMediaApiStyle.adapter = simpleAdapter(mediaApiStyleLabels)
        b.spnImageSizeField.adapter = simpleAdapter(imageSizeFieldLabels)
        b.spnImageRatio.adapter = simpleAdapter(imageRatioLabels)
        // 选完立刻把「这套格式发什么字段」写清楚，不用去猜
        val mediaHintListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshMediaHints()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        b.spnMediaApiStyle.onItemSelectedListener = mediaHintListener
        b.spnImageSizeField.onItemSelectedListener = mediaHintListener
        b.spnImageRatio.onItemSelectedListener = mediaHintListener
        // 视频两格同样给一句人话解释：百炼原样发参数，OpenAI 兼容换像素
        b.spnVideoResolution.onItemSelectedListener = mediaHintListener
        b.spnVideoRatio.onItemSelectedListener = mediaHintListener

        // 思考参数写法：一格下拉，选项保持单行（跟「思考强度」一样紧凑），详细说明只显当前所选那一条
        b.spnStyle.adapter = simpleAdapter(styleTitles)
        b.spnStyle.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                b.tvStyleNow.text = styleHints.getOrElse(position) { "" }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        refreshStyleNow()
        refreshMediaHints()

        modelAdapter = ModelAdapter()
        b.rvModels.layoutManager = LinearLayoutManager(this)
        b.rvModels.adapter = modelAdapter
        // 固定高度列表只在窗口内滚动，到边缘不把剩余滚动传给整页（关嵌套滚动）。
        b.rvModels.isNestedScrollingEnabled = false
        // 外层是 ScrollView，会抢竖直手势；列表内容确实可滚时先声明独占本次手势，
        // 内容不满一屏则不拦截，列表区域拖动照常滚整页。
        b.rvModels.addOnItemTouchListener(object : RecyclerView.OnItemTouchListener {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: android.view.MotionEvent): Boolean {
                if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                    val canScroll = rv.canScrollVertically(1) || rv.canScrollVertically(-1)
                    rv.parent.requestDisallowInterceptTouchEvent(canScroll)
                }
                return false
            }
            override fun onTouchEvent(rv: RecyclerView, e: android.view.MotionEvent) {}
            override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
        })

        b.btnSaveModel.setOnClickListener { saveModel() }
        b.btnAddModel.setOnClickListener { clearFormForAdd() }
        // 新页面自己输 BaseURL，不预填，避免把当前编辑中的模型信息带过去
        b.btnBrowseProviderModels.setOnClickListener {
            startActivity(ModelListActivity.intent(this))
        }
        b.btnSaveGlobal.setOnClickListener { saveGlobal() }
        b.btnSaveAdvanced.setOnClickListener { saveGlobal("高级设置已保存") }
        b.btnLoRemoteTest.setOnClickListener {
            Store.config.loRemoteAddr = b.etLoRemoteAddr.text.toString().trim()
            b.tvLoRemoteState.text = "正在连电脑…"
            Thread {
                val err = com.example.myai.util.LoRemote.health()
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    b.tvLoRemoteState.text = if (err == null) "连上了：电脑端 LibreOffice 就绪" else "连不上：$err"
                }
            }.start()
        }

        // 初始回填：第一个模型 + 已保存的全局设置
        if (Store.models.isNotEmpty()) fillForm(Store.models[0])
        b.etSystemPrompt1.setText(Store.config.systemPrompt1)
        b.etSystemPrompt2.setText(Store.config.systemPrompt2)
        b.etSystemPromptAgent.setText(Store.config.systemPromptAgent)
        b.cbAgentNormCoord.isChecked = Store.config.agentNormCoord
        b.cbWebSearchBaidu.isChecked = Store.config.webSearchBaiduEnabled
        b.etWebSearchBaiduApi.setText(Store.config.webSearchBaiduApi)
        b.etWebSearchBaiduKey.setText(Store.config.webSearchBaiduKey)
        b.etWebSearchBaiduModel.setText(Store.config.webSearchBaiduModel)
        b.etWebSearchBaiduCount.setText(Store.config.webSearchBaiduCount.toString())
        b.cbWebSearchVolc.isChecked = Store.config.webSearchVolcEnabled
        b.etWebSearchVolcApi.setText(Store.config.webSearchVolcApi)
        b.etWebSearchVolcKey.setText(Store.config.webSearchVolcKey)
        b.etWebSearchVolcCount.setText(Store.config.webSearchVolcCount.toString())
        b.etWebSearchVolcMaxSnippet.setText(Store.config.webSearchVolcMaxSnippet.toString())
        b.etMapApiKey.setText(Store.config.mapApiKey)
        b.etProxy.setText(Store.config.proxy)
        b.etUserBubbleLines.setText(Store.config.userBubbleLines.toString())
        b.etAiBubbleLines.setText(Store.config.aiBubbleLines.toString())
        b.etCodeBlockLines.setText(Store.config.codeBlockLines.toString())
        b.etAgentToolCallsPerStep.setText(Store.config.agentToolCallsPerStep.toString())
        b.etAgentToolConcurrency.setText(Store.config.agentToolConcurrency.toString())
        b.etDocPageLimit.setText(Store.config.docPageLimit.toString())
        b.etVideoFrameCount.setText(Store.config.videoFrameCount.toString())
        b.etVideoFrameIntervalSec.setText(Store.config.videoFrameIntervalSec.toString())
        b.etPreviewPageLimit.setText(Store.config.previewPageLimit.toString())
        b.etSheetLimit.setText(Store.config.sheetLimit.toString())
        b.etImageBudgetMb.setText(Store.config.imageBudgetMb.toString())
        b.etChartPoints.setText(Store.config.chartPoints.toString())
        b.etChartTextChars.setText(Store.config.chartTextChars.toString())
        b.cbAgentPreserveThinking.isChecked = Store.config.agentPreserveThinking
        b.cbSecurityMode.isChecked = Store.config.securityMode
        b.cbSendTime.isChecked = Store.config.sendTimeToModel
        b.cbSendLocation.isChecked = Store.config.sendLocationToModel
        b.cbLoRemote.isChecked = Store.config.loRemoteOn
        b.etLoRemoteAddr.setText(Store.config.loRemoteAddr)
        b.tvLoRemoteState.text = if (Store.config.loRemoteOn) "已开启：doc/docx/ppt/pptx 会先发往 " + (Store.config.loRemoteAddr.ifBlank { "(地址还没填)" }) else "已关闭：全部走本机原生渲染"

        // 局域网 API 网关
        b.cbLanApi.isChecked = Store.config.lanApiEnabled
        b.etLanApiPort.setText(Store.config.lanApiPort.toString())
        b.etLanApiKey.setText(Store.config.lanApiKey)
        b.etTunnelToken.setText(Store.config.tunnelToken)
        b.etTunnelHost.setText(Store.config.tunnelHost)
        refreshLanApiState()
        b.btnLanApiKeyNew.setOnClickListener {
            b.etLanApiKey.setText(ApiGateway.newKey())
            toast("已生成新密钥，点「保存高级设置」后生效")
        }
        b.btnLanApiKeyCopy.setOnClickListener {
            val k = b.etLanApiKey.text.toString().trim()
            if (k.isEmpty()) {
                toast("密钥是空的，先点「换一个」或直接保存（会自动生成）")
            } else {
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("MyAI API Key", k))
                toast("密钥已复制")
            }
        }
        // 勾选框语义为「生成中也实时折叠」，变量 aiCollapseWhenDone 语义为「仅完成后折叠」，二者相反。
        b.cbAiCollapseWhenDone.isChecked = !Store.config.aiCollapseWhenDone

        // 内网穿透：Cloudflare 快速隧道，把上面的局域网接口映射成公网临时地址
        b.btnTunnelCopy.isEnabled = false
        b.btnTunnel.setOnClickListener {
            if (Cloudflared.running) {
                TunnelService.stop(this)
                toast("正在停止内网穿透")
                b.btnTunnel.postDelayed({ refreshTunnelState() }, 400)
                return@setOnClickListener
            }
            if (!Store.config.lanApiEnabled) {
                toast("先打开上面的「局域网 API 接口」开关并保存——穿透映射的就是这个接口")
                return@setOnClickListener
            }
            val err = ApiGateway.ensureStarted(this)
            if (err != null) {
                toast("网关没起来：$err")
                return@setOnClickListener
            }
            // 这两个框经常是"刚粘进去还没按保存就点了开启"，所以点按钮时先把它们写进配置，
            // 免得用户看到的是上一次（甚至空的）Token 跑出来的结果。
            Store.config.tunnelToken = b.etTunnelToken.text.toString().trim()
            Store.config.tunnelHost = b.etTunnelHost.text.toString().trim()
                .removePrefix("https://").removePrefix("http://").trimEnd('/')
            Store.saveConfig()
            TunnelService.start(this)
            toast("正在连接 Cloudflare，一般 5~15 秒出地址")
            b.btnTunnel.postDelayed({ refreshTunnelState() }, 800)
        }
        b.btnTunnelCopy.setOnClickListener {
            val u = Cloudflared.url
            if (u == null) {
                toast("还没拿到公网地址，等几秒再点一次")
                return@setOnClickListener
            }
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("myai tunnel", "$u/v1"))
            toast("已复制：$u/v1")
        }
        refreshTunnelState()

        // 主题选择器
        val themeOptions = arrayOf("跟随系统", "浅色", "深色", "纯黑 (AMOLED)")
        val themeValues = arrayOf("system", "light", "dark", "black")
        b.spTheme.adapter = simpleAdapter(themeOptions)
        b.spTheme.setSelection(themeValues.indexOf(Store.config.theme).coerceAtLeast(0))

        // 联网搜索两个开关互斥：勾选一个自动取消另一个（一次最多只能启用一个）
        b.cbWebSearchBaidu.setOnCheckedChangeListener { _, checked ->
            if (checked && b.cbWebSearchVolc.isChecked) b.cbWebSearchVolc.isChecked = false
        }
        b.cbWebSearchVolc.setOnCheckedChangeListener { _, checked ->
            if (checked && b.cbWebSearchBaidu.isChecked) b.cbWebSearchBaidu.isChecked = false
        }

        // 后台保活直达：命中厂商私有页就打开，没有则退回系统应用详情（OPPO/三星本就把开关放在详情页里）。
        val vendor = VendorGuide.vendorOf()
        b.tvKeepVendor.text = "当前厂商：${vendor ?: "标准 Android"}（${Build.MANUFACTURER} · ${Build.BRAND}）"
        b.btnKeepBattery.setOnClickListener { openKeep(VendorGuide.Switch.BACKGROUND, "省电策略/后台高耗电") }
        b.btnKeepAutostart.setOnClickListener { openKeep(VendorGuide.Switch.AUTOSTART, "自启动管理") }
        b.btnKeepDetails.setOnClickListener { VendorGuide.openAppDetails(this) }

        // 内置 ADB（无线调试）
        b.cbAdbEnabled.isChecked = Store.config.adbEnabled
        b.etAdbOutputLimitKb.setText(Store.config.adbOutputLimitKb.toString())
        b.etMcpOutputLimitChars.setText(Store.config.mcpOutputLimitChars.toString())
        b.etAttachInlineChars.setText(Store.config.attachInlineChars.toString())
        b.etArtifactMaxChars.setText(Store.config.artifactMaxChars.toString())
        b.etArtifactReadLines.setText(Store.config.artifactReadLines.toString())
        b.etArtifactSubMax.setText(Store.config.artifactSubMax.toString())
        b.etArtifactSubConfirm.setText(Store.config.artifactSubConfirm.toString())
        b.etArtifactMaxCount.setText(Store.config.artifactMaxCount.toString())
        b.etToolArgsMaxChars.setText(Store.config.toolArgsMaxChars.toString())
        b.etBrowserResolveMax.setText(Store.config.browserResolveMax.toString())
        // 录音：采样率两档 + 降噪开关，默认 16k 加降噪（识别够用、体积小、嘈杂环境更稳）
        b.spnAudioSampleRate.adapter = simpleAdapter(audioSampleRateLabels)
        b.spnAudioSampleRate.setSelection(if (Store.config.audioSampleRate == 44100) 1 else 0)
        b.cbAudioNoiseSuppress.isChecked = Store.config.audioNoiseSuppress
        b.cbAdbEnabled.setOnCheckedChangeListener { _, checked ->
            com.example.myai.net.Skills.setEnabled("adb", checked)
            Store.saveConfig()
        }
        b.btnAdbPair.setOnClickListener {
            ensureNotificationPermission()
            com.example.myai.adb.AdbPairingService.start(this)
            android.widget.Toast.makeText(this, "已显示通知：下拉通知栏点「配对」输入 IP:配对端口 配对码", android.widget.Toast.LENGTH_LONG).show()
        }
        b.btnAdbWireless.setOnClickListener { openWirelessDebugging() }
        refreshAdbStatus()
    }

    override fun onResume() {
        super.onResume()
        if (::b.isInitialized) {
            refreshAdbStatus()
            // 隧道地址是异步出来的，进页面就把轮询挂上
            startTunnelPoll()
        }
    }

    override fun onPause() {
        stopTunnelPoll()
        super.onPause()
    }

    private fun refreshAdbStatus() {
        b.tvAdbStatus.text = "状态：" + com.example.myai.adb.AdbManager.statusText()
    }

    private fun openWirelessDebugging() {
        val candidates = listOf(
            android.content.Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"),
            android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            android.content.Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)
        )
        for (i in candidates) {
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { startActivity(i) }.isSuccess) return
        }
        android.widget.Toast.makeText(this, "请在 设置→开发者选项 手动打开「无线调试」", android.widget.Toast.LENGTH_LONG).show()
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
            == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        ActivityCompat.requestPermissions(this, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 0x4D01)
    }

    private fun openKeep(sw: VendorGuide.Switch, name: String) {
        if (VendorGuide.open(this, sw)) {
            b.tvKeepHint.text = "已尝试打开${name}页，请在其中把本应用设为允许。"
        } else {
            b.tvKeepHint.text = "本 ROM 没有独立的${name}页，已退回系统「应用详情」，请在其中找电池/自启动相关项。"
            VendorGuide.openAppDetails(this)
        }
    }

    private fun simpleAdapter(items: Array<String>): ArrayAdapter<String> =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    /** 给密钥框尾部小眼睛加切换：点一下明文/密文互切（睁眼显示、闭眼隐藏），状态由当前变换方式判断。 */
    private fun setupSecretToggle() {
        attachEyeToggle(b.etApiKey)
        attachEyeToggle(b.etWebSearchBaiduKey)
        attachEyeToggle(b.etWebSearchVolcKey)
        attachEyeToggle(b.etMapApiKey)
    }

    private fun attachEyeToggle(et: android.widget.EditText) {
        et.setOnTouchListener { v, e ->
            val tv = v as android.widget.EditText
            val dr = tv.compoundDrawables[2] ?: return@setOnTouchListener false
            if (e.x < tv.width - tv.paddingRight - dr.bounds.width()) return@setOnTouchListener false
            if (e.action == android.view.MotionEvent.ACTION_UP) {
                val hidden = tv.transformationMethod is android.text.method.PasswordTransformationMethod
                tv.inputType = if (hidden)
                    android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                else
                    android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                tv.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    0, 0, if (hidden) R.drawable.ic_eye_open else R.drawable.ic_eye_closed, 0)
                tv.setSelection(tv.text?.length ?: 0)
                tv.performClick()
            }
            true
        }
    }

    /** 惩罚值回填：0 显示成「0」，不要显示成「0.0」，其余原样。 */
    private fun numText(v: Double): String = if (v == 0.0) "0" else v.toString()

    // ---- 思考参数写法 ----
    private val styleValues = arrayOf("auto", "deepseek", "qwen", "kimi", "glm", "minimax", "openai_echo", "silent")
    private val styleTitles = arrayOf(
        "默认（OpenAI 兼容那套）",
        "DeepSeek 专用（开关+三档）",
        "千问专用（只有开关）",
        "Kimi 专用（三档，不发温度）",
        "智谱 GLM 专用（四档）",
        "MiniMax 专用（开关+档位）",
        "OpenAI 兼容 + 上传思考草稿",
        "一个都不发（严格中转站用）"
    )

    /** 展开时每一档下面那行小字：讲清发什么字段、档位折算、历史思考回不回传。 */
    private val styleHints = arrayOf(
        "App 最早的做法。思考强度选什么就原样发 reasoning_effort，同时补一句 enable_thinking:true（有些端点挂了复杂工具清单后" +
            "默认关思考，只有它能喊醒，比如 SiliconFlow 的 Qwen3-8B 配 ask_user）；思考强度选「关闭」时不发思考参数、交给服务端默认，" +
            "要真关用「临时设置→关闭思考」。" +
            "不看模型名，也不把历史轮的思考打包回传；端点不认这个字段会 400，App 会自动剥掉参数重试，" +
            "实在不认就退到「一个都不发」。原生视频按 OpenAI 兼容 video_url 把完整 MP4 的 data URL 发给模型。",
        "发 thinking:{type: enabled/disabled} 加 reasoning_effort（只认 low/high/max：「低/高/最大」是原值，" +
            "「最小」并到 low、「中/极高」并到 high）。带工具时必须回传历史思考，否则 400（多花 token）。" +
            "思考开着时它会忽略温度；DeepSeek 官方公开 Chat Completions 当前未文档化原生视频输入，视频继续抽帧降级，不臆造视频字段。",
        "只发 enable_thinking: true/false。千问不分档，思考强度选哪一档都只是「开思考」这一个意思；原生视频走 DashScope 兼容 video_url，默认 fps=2。",
        "只发顶层 reasoning_effort（low/high/max，默认 max），K3 不支持 thinking、思考关不掉；" +
            "按官方要求不再显式发温度（固定 1.0），历史思考原样回传（会计 token）；Moonshot 官方当前未文档化直接视频输入，视频继续抽帧降级。",
        "发 reasoning_effort（low/medium/high/max，传它不认的取值会直接报错，所以先折算：" +
            "「最小/低」→low、「中」→medium、「高/极高/最大」→high 或 max）。关思考发 thinking:{type: disabled}，" +
            "历史思考一起回传；原生视频走 GLM 兼容 video_url。",
        "发 thinking:{type: enabled/disabled} 加 reasoning_effort 原样（low/medium/high/xhigh/max 与这里同名）。" +
            "历史思考一起回传；MiniMax 走 DashScope 兼容视频格式时用 video_url，默认 fps=1。",
        "发的字段和「默认」一模一样：思考强度选什么就原样发 reasoning_effort 外加 enable_thinking:true，思考强度选「关闭」时不发思考参数、" +
            "「临时设置→关闭思考」才发 enable_thinking:false，不看模型名。区别只在于把之前几轮模型自己的思考内容也一并传回去（历史 assistant 消息带 reasoning_content），" +
            "它接着上次的思路答、前后更连贯；代价是历史变长、更费 token。若端点不认这个字段会报 400，App 会自动剥掉参数重试；视频仍按 OpenAI 兼容 video_url 发送。",
        "思考开不开、开多强全交给服务端或中转站自己决定：档位、开关、历史思考草稿一个字节都不发，「思考强度」那一格等于没填。" +
            "只在别家写法都报 400（地址对多余参数做严格校验）时才用；App 内部请求失败自动兜底退到的也是这一档；这一档只关思考参数，视频仍按 OpenAI 兼容 video_url 发送。"
    )

    private fun refreshStyleNow() {
        b.tvStyleNow.text = styleHints.getOrElse(b.spnStyle.selectedItemPosition) { "" }
    }

    /** 三个下拉下方的说明：先说这套格式发什么字段，再说选错的后果（App 会自动去掉尺寸重试，不会直接出不了图）。 */
    private fun refreshMediaHints() {
        b.tvMediaApiStyleHint.text =
            when (mediaApiStyleValues.getOrElse(b.spnMediaApiStyle.selectedItemPosition) { "auto" }) {
                "dashscope" ->
                    "百炼原生：content 数组里同时放提示词和参考图，尺寸写 parameters.size（1024*1024，星号分隔）。" +
                        "地址一般填 .../services/aigc/multimodal-generation/generation。"
                "siliconflow" ->
                    "硅基流动：prompt + n/batch_size + image_size，参考图放 image 字段（一次只能一张）。"
                "openai" ->
                    "OpenAI 兼容：prompt + n，参考图放 image 字段。官方 /v1/images/generations 与多数中转站都用这套，尺寸字段看下一项。"
                else ->
                    "自动＝按地址判断：含 dashscope / aliyuncs → 百炼原生；siliconflow.cn → 硅基流动；其余按 OpenAI 兼容。" +
                        "它只决定发什么字段，不改地址，升级后老配置的行为完全不变。"
            }
        val sizeFieldHint = when (imageSizeFieldValues.getOrElse(b.spnImageSizeField.selectedItemPosition) { "auto" }) {
            "size" -> "发 size（如 1024x1024，宽x高）。OpenAI 官方和大多数中转站认这个。"
            "image_size" -> "发 image_size（如 1024x1024）。硅基流动认这个。"
            "aspect_ratio" -> "只发 aspect_ratio（如 16:9），像素由服务端自己算。必须先在上面选比例，没选会自动退回发 size。"
            "none" -> "什么都不发，尺寸完全交给服务端默认（多数落到 1024×1024）。"
            else -> "自动＝沿用老行为：硅基流动发 image_size，其它非百炼接口一律不发尺寸。"
        }
        b.tvImageSizeFieldHint.text = sizeFieldHint +
            " 这一项只对非百炼接口生效（百炼的尺寸永远进 parameters.size）；字段选错被 400/422 拒掉时，App 会去掉尺寸自动重试一次，不会直接出不了图。"
        b.tvImageRatioHint.text = ratioHint
        val res = videoResolutionOptions.getOrElse(b.spnVideoResolution.selectedItemPosition) { "480P" }
        val vRatio = videoRatioOptions.getOrElse(b.spnVideoRatio.selectedItemPosition) { "adaptive" }
        b.tvVideoHint.text =
            "百炼：resolution、ratio、duration 三个参数原样发（现在 $res / $vRatio）。" +
                "OpenAI 兼容接口只发 size=$res 这个档位：这类接口基本只认 480/720/1080 三档，" +
                "塞具体像素反而会被拒；画幅比例也只有百炼认，兼容接口没有对应字段。"
    }

    /** 按存的写法选中对应那档；已废弃的写法按 ChatApi 里的兼容映射对齐（none→上传草稿、thinking_type→MiniMax），免得界面显示的和实际发的不一致。 */
    private fun applyStyleSelection(style: String) {
        val key = when (style) {
            "none" -> "openai_echo"
            "thinking_type" -> "minimax"
            else -> style
        }
        val idx = styleValues.indexOf(key)
        b.spnStyle.setSelection(if (idx >= 0) idx else 0)
    }

    private fun currentStyle(): String = styleValues.getOrElse(b.spnStyle.selectedItemPosition) { "auto" }

    // ---- 表单回填 ----

    private fun fillForm(m: ModelConfig) {
        editingModel = m
        filling = true
        b.etDisplayName.setText(m.displayName)
        b.etModelId.setText(m.modelId)
        b.etBaseUrl.setText(if (m.isLocal) "local://model（本地推理，不需要填网络地址）" else m.baseUrl)
        b.etApiKey.setText(if (m.isLocal) "本地模型无需 API Key" else m.apiKey)
        // 本地模型这三项由导入流程决定，禁掉防止误改后连不上
        b.etModelId.isEnabled = !m.isLocal
        b.etBaseUrl.isEnabled = !m.isLocal
        b.etApiKey.isEnabled = !m.isLocal
        val tierIdx = tierValues.indexOf(m.contextWindow)
        b.spnTier.setSelection(if (tierIdx >= 0) tierIdx else tierLabels.size - 1)
        b.etContextSize.setText(m.contextWindow.toString())
        b.etInputLimit.setText(if (m.inputLimit > 0) m.inputLimit.toString() else "")
        b.etOutputLimit.setText(if (m.outputLimit > 0) m.outputLimit.toString() else "")
        b.etTemperature.setText(m.temperature.toString())
        b.etPresencePenalty.setText(numText(m.presencePenalty))
        b.etFrequencyPenalty.setText(numText(m.frequencyPenalty))
        val rIdx = reasoningWires.indexOf(m.reasoningEffort)
        b.spnReasoning.setSelection(if (rIdx >= 0) rIdx else 0)
        applyStyleSelection(m.reasoningStyle)
        b.cbVision.isChecked = m.supportVision
        b.cbImageOutput.isChecked = m.imageOutput
        b.cbImageToImage.isChecked = m.imageToImage
        b.cbMultiReference.isChecked = m.multiReference
        b.cbVideoOutput.isChecked = m.videoOutput
        b.cbImageToVideo.isChecked = m.imageToVideo
        b.cbAudioOutput.isChecked = m.audioOutput
        b.cbAudioInput.isChecked = m.audioInput
        b.cbVideoUnderstanding.isChecked = m.videoUnderstanding
        b.cbSupportsTools.isChecked = m.supportsTools
        b.etImageSize.setText(m.imageSize)
        val apiStyleIdx = mediaApiStyleValues.indexOf(m.mediaApiStyle)
        b.spnMediaApiStyle.setSelection(if (apiStyleIdx >= 0) apiStyleIdx else 0)
        val sizeFieldIdx = imageSizeFieldValues.indexOf(m.imageSizeField)
        b.spnImageSizeField.setSelection(if (sizeFieldIdx >= 0) sizeFieldIdx else 0)
        val imageRatioIdx = imageRatioValues.indexOf(m.imageAspectRatio)
        b.spnImageRatio.setSelection(if (imageRatioIdx >= 0) imageRatioIdx else 0)
        b.cbPromptExtend.isChecked = m.imagePromptExtend
        b.etMediaBaseUrl.setText(m.mediaBaseUrl)
        val resIdx = videoResolutionOptions.indexOf(m.videoResolution)
        b.spnVideoResolution.setSelection(if (resIdx >= 0) resIdx else 0)
        val ratioIdx = videoRatioOptions.indexOf(m.videoRatio)
        b.spnVideoRatio.setSelection(if (ratioIdx >= 0) ratioIdx else 0)
        b.etVideoDuration.setText(m.videoDuration.toString())
        b.etAudioVoice.setText(m.audioVoice)
        b.etAudioFormat.setText(m.audioFormat)
        filling = false
        refreshStyleNow()
        refreshMediaHints()
    }

    // ---- 新增：清空表单 ----

    /** 「新增模型」：把下方所有输入清空、开关复位，editingModel 置空，保存时走新建分支。 */
    private fun clearFormForAdd() {
        editingModel = null
        filling = true
        b.etDisplayName.setText("")
        b.etModelId.setText("")
        b.etBaseUrl.setText("")
        b.etApiKey.setText("")
        b.etModelId.isEnabled = true
        b.etBaseUrl.isEnabled = true
        b.etApiKey.isEnabled = true
        b.spnTier.setSelection(0)
        b.etContextSize.setText("")
        b.etInputLimit.setText("")
        b.etOutputLimit.setText("")
        b.etTemperature.setText("")
        b.etPresencePenalty.setText("0")
        b.etFrequencyPenalty.setText("0")
        b.spnReasoning.setSelection(0)
        applyStyleSelection("auto")
        b.cbVision.isChecked = false
        b.cbImageOutput.isChecked = false
        b.cbImageToImage.isChecked = false
        b.cbMultiReference.isChecked = false
        b.cbVideoOutput.isChecked = false
        b.cbImageToVideo.isChecked = false
        b.cbAudioOutput.isChecked = false
        b.cbAudioInput.isChecked = false
        b.cbVideoUnderstanding.isChecked = false
        b.cbSupportsTools.isChecked = true
        b.etImageSize.setText("")
        b.spnMediaApiStyle.setSelection(0)
        b.spnImageSizeField.setSelection(0)
        b.spnImageRatio.setSelection(0)
        b.cbPromptExtend.isChecked = false
        b.etMediaBaseUrl.setText("")
        b.spnVideoResolution.setSelection(0)
        b.spnVideoRatio.setSelection(0)
        b.etVideoDuration.setText("")
        b.etAudioVoice.setText("")
        b.etAudioFormat.setText("")
        filling = false
        refreshStyleNow()
        refreshMediaHints()
        b.etDisplayName.requestFocus()
    }

    // ---- 保存 ----

    private fun saveModel() {
        val displayName = b.etDisplayName.text.toString().trim()
        val modelId = b.etModelId.text.toString().trim()
        val baseUrl = b.etBaseUrl.text.toString().trim()
        val apiKey = b.etApiKey.text.toString().trim()
        // 本地模型（local://）不走网络，没有 BaseURL/ApiKey，校验与写回都要单独处理
        val isLocalEdit = editingModel?.isLocal == true
        if (!isLocalEdit) {
            if (modelId.isEmpty() || baseUrl.isEmpty() || apiKey.isEmpty()) {
                toast("请填写 ModelId、BaseURL 与 ApiKey")
                return
            }
            if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
                toast("BaseURL 必须以 http:// 或 https:// 开头")
                return
            }
        }
        val ctx = b.etContextSize.text.toString().toIntOrNull()?.coerceIn(256, 2000000) ?: 8192
        val inputLimit = b.etInputLimit.text.toString().trim().toIntOrNull()?.coerceIn(0, 2000000) ?: 0
        val outputLimit = b.etOutputLimit.text.toString().trim().toIntOrNull()?.coerceIn(0, 2000000) ?: 0
        val temperature = b.etTemperature.text.toString().trim().toDoubleOrNull()?.coerceIn(0.0, 2.0) ?: 0.7
        // 留空或 0 → 0.0＝不发这两个字段，跟以前完全一样；只有真填了数字才下发
        val presencePenalty = b.etPresencePenalty.text.toString().trim().toDoubleOrNull()?.coerceIn(-2.0, 2.0) ?: 0.0
        val frequencyPenalty = b.etFrequencyPenalty.text.toString().trim().toDoubleOrNull()?.coerceIn(-2.0, 2.0) ?: 0.0
        val reasoning = reasoningWires.getOrElse(b.spnReasoning.selectedItemPosition) { "" }
        val style = currentStyle()
        val vision = b.cbVision.isChecked
        val imageSize = b.etImageSize.text.toString().trim()
        val mediaApiStyle = mediaApiStyleValues.getOrElse(b.spnMediaApiStyle.selectedItemPosition) { "auto" }
        val imageSizeField = imageSizeFieldValues.getOrElse(b.spnImageSizeField.selectedItemPosition) { "auto" }
        val imageRatio = imageRatioValues.getOrElse(b.spnImageRatio.selectedItemPosition) { "" }
        val promptExtend = b.cbPromptExtend.isChecked
        val mediaBaseUrl = b.etMediaBaseUrl.text.toString().trim()
        val videoRes = videoResolutionOptions.getOrElse(b.spnVideoResolution.selectedItemPosition) { "480P" }
        val videoRatio = videoRatioOptions.getOrElse(b.spnVideoRatio.selectedItemPosition) { "adaptive" }
        val videoDur = b.etVideoDuration.text.toString().trim().toIntOrNull()?.coerceIn(1, 60) ?: 5

        // 编辑态就地更新 editingModel（改显示名称/ModelId 也只更新该条，不会变成新模型）；
        // 新增态（editingModel==null，由「新增模型」按钮置空）新建一条，并把 editingModel 指向它，
        // 之后再次点保存就地更新这条新模型，不会重复新增。
        val target = editingModel
        if (target != null) {
            target.displayName = displayName
            // 本地模型的 modelId 就是磁盘文件名，改了会找不到文件，保持原样
            if (!target.isLocal) target.modelId = modelId
            if (target.isLocal) {
                target.baseUrl = "local://model"
                target.apiKey = ""
            } else {
                target.baseUrl = baseUrl
                target.apiKey = apiKey
            }
            target.contextWindow = ctx
            target.supportVision = vision
            target.reasoningEffort = reasoning
            target.reasoningStyle = style
            target.inputLimit = inputLimit
            target.outputLimit = outputLimit
            target.temperature = temperature
            target.presencePenalty = presencePenalty
            target.frequencyPenalty = frequencyPenalty
            target.imageOutput = b.cbImageOutput.isChecked
            target.imageToImage = b.cbImageToImage.isChecked
            target.multiReference = b.cbMultiReference.isChecked
            target.videoOutput = b.cbVideoOutput.isChecked
            target.imageToVideo = b.cbImageToVideo.isChecked
            target.audioOutput = b.cbAudioOutput.isChecked
            target.audioInput = b.cbAudioInput.isChecked
            target.videoUnderstanding = b.cbVideoUnderstanding.isChecked
            target.supportsTools = b.cbSupportsTools.isChecked
            target.imageSize = imageSize
            target.mediaApiStyle = mediaApiStyle
            target.imageSizeField = imageSizeField
            target.imageAspectRatio = imageRatio
            target.imagePromptExtend = promptExtend
            target.mediaBaseUrl = mediaBaseUrl
            target.videoResolution = videoRes
            target.videoRatio = videoRatio
            target.videoDuration = videoDur
            target.audioVoice = b.etAudioVoice.text.toString().trim().ifBlank { "alloy" }
            target.audioFormat = b.etAudioFormat.text.toString().trim().ifBlank { "wav" }
        } else {
            val created = ModelConfig(displayName, baseUrl, apiKey, modelId, ctx, vision, reasoning,
                reasoningStyle = style,
                inputLimit = inputLimit, outputLimit = outputLimit, temperature = temperature,
                presencePenalty = presencePenalty, frequencyPenalty = frequencyPenalty,
                supportsTools = b.cbSupportsTools.isChecked,
                imageOutput = b.cbImageOutput.isChecked, imageToImage = b.cbImageToImage.isChecked,
                multiReference = b.cbMultiReference.isChecked,
                videoOutput = b.cbVideoOutput.isChecked, imageToVideo = b.cbImageToVideo.isChecked,
                audioOutput = b.cbAudioOutput.isChecked,
                audioInput = b.cbAudioInput.isChecked,
                videoUnderstanding = b.cbVideoUnderstanding.isChecked,
                imageSize = imageSize, imagePromptExtend = promptExtend,
                mediaApiStyle = mediaApiStyle, imageSizeField = imageSizeField, imageAspectRatio = imageRatio,
                videoResolution = videoRes, videoRatio = videoRatio, videoDuration = videoDur,
                audioVoice = b.etAudioVoice.text.toString().trim().ifBlank { "alloy" },
                audioFormat = b.etAudioFormat.text.toString().trim().ifBlank { "wav" },
                mediaBaseUrl = mediaBaseUrl)
            Store.models.add(created)
            editingModel = created
        }
        Store.saveModels()
        modelAdapter.notifyDataSetChanged()
        setResult(RESULT_OK)
        toast(if (target != null) "模型已更新" else "模型已添加")
    }

    private fun saveGlobal(msg: String = "全局设置已保存") {
        Store.config.systemPrompt1 = b.etSystemPrompt1.text.toString()
        Store.config.systemPrompt2 = b.etSystemPrompt2.text.toString()
        Store.config.systemPromptAgent = b.etSystemPromptAgent.text.toString()
        Store.config.agentNormCoord = b.cbAgentNormCoord.isChecked
        Store.config.webSearchBaiduEnabled = b.cbWebSearchBaidu.isChecked
        Store.config.webSearchBaiduApi = b.etWebSearchBaiduApi.text.toString().trim()
        Store.config.webSearchBaiduKey = b.etWebSearchBaiduKey.text.toString().trim()
        Store.config.webSearchBaiduModel = b.etWebSearchBaiduModel.text.toString().trim()
        Store.config.webSearchBaiduCount = b.etWebSearchBaiduCount.text.toString().trim().toIntOrNull()?.coerceIn(1, 50) ?: 5
        Store.config.webSearchVolcEnabled = b.cbWebSearchVolc.isChecked
        Store.config.webSearchVolcApi = b.etWebSearchVolcApi.text.toString().trim()
        Store.config.webSearchVolcKey = b.etWebSearchVolcKey.text.toString().trim()
        Store.config.webSearchVolcCount = b.etWebSearchVolcCount.text.toString().trim().toIntOrNull()?.coerceIn(1, 20) ?: 5
        Store.config.webSearchVolcMaxSnippet = b.etWebSearchVolcMaxSnippet.text.toString().trim().toIntOrNull()?.coerceIn(0, 3000) ?: 500
        Store.config.mapApiKey = b.etMapApiKey.text.toString().trim()
        Store.config.proxy = b.etProxy.text.toString().trim()
        Store.config.userBubbleLines = b.etUserBubbleLines.text.toString().trim().toIntOrNull()?.coerceIn(0, 50) ?: 0
        Store.config.aiBubbleLines = b.etAiBubbleLines.text.toString().trim().toIntOrNull()?.coerceIn(0, 50) ?: 0
        Store.config.codeBlockLines = b.etCodeBlockLines.text.toString().trim().toIntOrNull()?.coerceIn(0, 200) ?: 17
        Store.config.agentToolCallsPerStep = b.etAgentToolCallsPerStep.text.toString().trim().toIntOrNull()?.coerceIn(1, 64) ?: 16
        Store.config.agentToolConcurrency = b.etAgentToolConcurrency.text.toString().trim().toIntOrNull()?.coerceIn(1, 8) ?: 4
        Store.config.docPageLimit = b.etDocPageLimit.text.toString().trim().toIntOrNull()?.coerceIn(1, 100) ?: 30
        Store.config.videoFrameCount = b.etVideoFrameCount.text.toString().trim().toIntOrNull()?.coerceIn(1, 30) ?: 8
        Store.config.videoFrameIntervalSec = b.etVideoFrameIntervalSec.text.toString().trim().toDoubleOrNull()?.coerceIn(0.0, 60.0) ?: 0.0
        Store.config.previewPageLimit = b.etPreviewPageLimit.text.toString().trim().toIntOrNull()?.coerceIn(1, 300) ?: 60
        Store.config.sheetLimit = b.etSheetLimit.text.toString().trim().toIntOrNull()?.coerceIn(1, 200) ?: 40
        Store.config.imageBudgetMb = b.etImageBudgetMb.text.toString().trim().toIntOrNull()?.coerceIn(1, 15) ?: 8
        Store.config.chartPoints = b.etChartPoints.text.toString().trim().toIntOrNull()?.coerceIn(10, 200) ?: 60
        Store.config.chartTextChars = b.etChartTextChars.text.toString().trim().toIntOrNull()?.coerceIn(1000, 32000) ?: 8000
        Store.config.adbOutputLimitKb = b.etAdbOutputLimitKb.text.toString().trim().toIntOrNull()?.coerceIn(1, 256) ?: 16
        Store.config.mcpOutputLimitChars = b.etMcpOutputLimitChars.text.toString().trim().toIntOrNull()?.coerceIn(1000, 64000) ?: 24000
        Store.config.attachInlineChars = b.etAttachInlineChars.text.toString().trim().toIntOrNull()?.coerceIn(1_000, 20_000_000) ?: 200_000
        Store.config.artifactMaxChars = b.etArtifactMaxChars.text.toString().trim().toIntOrNull()?.coerceIn(10_000, 200_000_000) ?: 20_000_000
        Store.config.artifactReadLines = b.etArtifactReadLines.text.toString().trim().toIntOrNull()?.coerceIn(50, 20_000) ?: 2000
        Store.config.artifactSubMax = b.etArtifactSubMax.text.toString().trim().toIntOrNull()?.coerceIn(10, 100_000) ?: 200
        Store.config.artifactSubConfirm = b.etArtifactSubConfirm.text.toString().trim().toIntOrNull()?.coerceIn(1, 100_000) ?: 50
        Store.config.artifactMaxCount = b.etArtifactMaxCount.text.toString().trim().toIntOrNull()?.coerceIn(20, 5_000) ?: 300
        Store.config.toolArgsMaxChars = b.etToolArgsMaxChars.text.toString().trim().toIntOrNull()?.coerceIn(8_192, 20_000_000) ?: 200_000
        Store.config.browserResolveMax = b.etBrowserResolveMax.text.toString().trim().toIntOrNull()?.coerceIn(1, 20) ?: 6
        Store.config.audioSampleRate = if (b.spnAudioSampleRate.selectedItemPosition == 1) 44100 else 16000
        Store.config.audioNoiseSuppress = b.cbAudioNoiseSuppress.isChecked
        Store.config.agentPreserveThinking = b.cbAgentPreserveThinking.isChecked
        Store.config.loRemoteOn = b.cbLoRemote.isChecked
        Store.config.loRemoteAddr = b.etLoRemoteAddr.text.toString().trim()
        // 局域网 API 网关：密钥留空就自动生成一个，免得开着的接口没有锁
        Store.config.lanApiEnabled = b.cbLanApi.isChecked
        Store.config.lanApiPort = b.etLanApiPort.text.toString().trim().toIntOrNull()?.coerceIn(1024, 65535) ?: 18080
        val typedKey = b.etLanApiKey.text.toString().trim()
        Store.config.lanApiKey = if (typedKey.isBlank()) ApiGateway.newKey() else typedKey
        // 固定隧道（可选）：填了 Token+域名就走 Cloudflare 后台建好的隧道，地址固定、不受快速隧道限流
        Store.config.tunnelToken = b.etTunnelToken.text.toString().trim()
        Store.config.tunnelHost = b.etTunnelHost.text.toString().trim()
            .removePrefix("https://").removePrefix("http://").trimEnd('/')
        Store.config.aiCollapseWhenDone = !b.cbAiCollapseWhenDone.isChecked
        val themeValues = arrayOf("system", "light", "dark", "black")
        Store.config.theme = themeValues.getOrElse(b.spTheme.selectedItemPosition) { "system" }
        // 安全模式：防截屏/防录屏，当前页面立刻生效，其余页面进页面时由 App 的 lifecycle 回调套上
        Store.config.securityMode = b.cbSecurityMode.isChecked
        // 高级功能：是否把当前时间 / 当前位置写进系统提示词
        Store.config.sendTimeToModel = b.cbSendTime.isChecked
        Store.config.sendLocationToModel = b.cbSendLocation.isChecked
        Store.saveConfig()
        // 设置变了，之前缓存的「当前位置」作废，下条消息按新开关重新取
        com.example.myai.net.MapSkill.clearPromptLocationCache()
        SecureScreen.apply(this)
        // 保存后立刻按新配置起停网关，不用等下次开 App
        ApiGateway.ensureStarted(this)
        // 网关一关，穿透就没东西可映射了，顺手把隧道停掉，别留个空隧道在跑
        if (!Store.config.lanApiEnabled && Cloudflared.running) TunnelService.stop(this)
        b.etLanApiKey.setText(Store.config.lanApiKey)
        b.etLanApiPort.setText(Store.config.lanApiPort.toString())
        b.cbLanApi.isChecked = Store.config.lanApiEnabled
        refreshLanApiState()
        if (Store.config.lanApiEnabled && ApiGateway.lastError.isNotBlank()) {
            toast("网关未启动：${ApiGateway.lastError}")
            return
        }
        // 地图技能 / 位置发给模型：需要定位但还没给权限 → 借保存这个时机申请一次。
        // 不给也能用：地图会退到网络 IP 定位（只精确到城市）；位置开关此时靠 IP 定位或干脆不发。
        if ((Store.config.mapApiKey.isNotBlank() || Store.config.sendLocationToModel) &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION), 0x4D02)
        }
        setResult(RESULT_OK)
        toast(if (Store.config.securityMode) "$msg｜安全模式已开启，截屏会被系统拦下" else msg)
    }

    /** 内网穿透那几行：按钮文案 + 公网地址 + 报错，全部按 Cloudflared 的实时状态刷新。 */
    private fun refreshTunnelState() {
        b.btnTunnel.text = if (Cloudflared.running) "停止内网穿透" else "开启内网穿透"
        b.btnTunnelCopy.isEnabled = Cloudflared.url != null
        val u = Cloudflared.url
        val err = Cloudflared.lastError
        b.tvTunnelState.text = when {
            u != null ->
                "公网地址：$u/v1\n" +
                    if (Store.config.tunnelToken.isNotBlank())
                        "这是你自己建的固定隧道，地址不会变；用原来的 Bearer 密钥就能调。完整日志：files/tunnel.log"
                    else
                        "用原来的 Bearer 密钥就能调，电脑在任何网络下都能连；这是 Cloudflare 快速隧道，临时地址，" +
                            "停掉或重启会换一个新地址。完整日志：files/tunnel.log"
            Cloudflared.connected && u == null ->
                "隧道已连上。地址就是你在 Cloudflare 后台给这个隧道绑的域名 + /v1；" +
                    "想让它显示出来并支持一键复制，就把那个域名填在上面的第二个框里（不填也能正常用）。"
            Cloudflared.running ->
                if (err.isNotBlank()) "连接中出问题：$err" else "正在连接 Cloudflare…（首次约 5~15 秒）"
            err.isNotBlank() -> "已停止：$err"
            else ->
                "未开启。开启后手机在任何网络下都能被公网调用，不需要公网 IP、不用在路由器上映射端口；" +
                    "前提是先打开上面的「局域网 API 接口」并保存。\n" +
                    "上面两个输入框留空＝走免登录的快速隧道（临时随机域名，可能被 Cloudflare 限流）；" +
                    "填 Token + 固定域名＝走你自己的隧道，地址稳定。"
        }
    }

    /** 面板每秒钟拉一次状态，隧道地址是异步出来的，不轮询界面就不会更新。 */
    private var tunnelPoll: Runnable? = null

    private fun startTunnelPoll() {
        if (tunnelPoll != null) return
        val r = object : Runnable {
            override fun run() {
                refreshTunnelState()
                b.tvTunnelState.postDelayed(this, 1000)
            }
        }
        tunnelPoll = r
        b.tvTunnelState.postDelayed(r, 0)
    }

    private fun stopTunnelPoll() {
        tunnelPoll?.let { b.tvTunnelState.removeCallbacks(it) }
        tunnelPoll = null
    }

    /** 高级页那一行状态：开没开、地址是什么、起不来是什么原因 */
    private fun refreshLanApiState() {
        if (!Store.config.lanApiEnabled) {
            b.tvLanApiState.text = "已关闭：不监听任何端口"
            return
        }
        val url = ApiGateway.url()
        val p = ApiGateway.port.takeIf { it > 0 } ?: Store.config.lanApiPort
        b.tvLanApiState.text = when {
            url != null -> "接口地址：$url/v1　模型 ${Store.models.count { !(it.isLocal && it.localVision) }} 个，已就绪"
            ApiGateway.lastError.isNotBlank() -> "启动失败：${ApiGateway.lastError}"
            else -> "已开启，端口 $p。同一 WiFi 下用 http://手机IP:$p/v1（点保存后立即生效）"
        }
    }

    private fun toast(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    // ---- 已保存模型列表 ----

    inner class ModelAdapter : RecyclerView.Adapter<ModelAdapter.Holder>() {
        inner class Holder(val binding: ItemModelBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(ItemModelBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = Store.models.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val m = Store.models[position]
            holder.binding.tvModelName.text = m.label()
            // 本地模型没有 ModelId，改成显示体积和可用状态，一眼能区分是本地还是 HTTP
            holder.binding.tvModelId.text = if (m.isLocal) {
                val size = java.io.File(m.localPath).let {
                    if (it.exists()) String.format("%.0f MB", it.length() / 1048576.0) else "文件缺失"
                }
                if (m.localVision) "本地视觉文件 · $size" else "本地模型 · $size · 走手机推理"
            } else {
                m.modelId
            }
            holder.binding.modelRoot.setOnClickListener { fillForm(m) }
            holder.binding.ivDeleteModel.setOnClickListener {
                AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("删除模型")
                    .setMessage("确定删除“${m.label()}”的配置吗？")
                    .setPositiveButton("删除") { _, _ ->
                        // 本地模型顺手删掉磁盘文件，几个 G 的文件不留在私有目录里
                        if (m.isLocal) {
                            if (com.example.myai.net.LocalServer.runningModelPath == m.localPath) {
                                com.example.myai.net.LocalServer.stop()
                            }
                            runCatching { java.io.File(m.localPath).takeIf { it.exists() }?.delete() }
                        }
                        Store.models.remove(m)
                        Store.saveModels()
                        notifyDataSetChanged()
                        setResult(RESULT_OK)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }
}