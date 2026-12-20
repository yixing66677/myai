package com.example.myai.agent

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.myai.data.Attachment
import com.example.myai.data.ModelConfig
import com.example.myai.data.MsgRole
import com.example.myai.data.SessionMessage
import com.example.myai.data.Store
import com.example.myai.net.ChatApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.coroutines.cancellation.CancellationException

/**
 * 自动操作编排器：感知（控件树 + 截图）→ 视觉模型决策 → 执行的闭环循环。
 *
 * 运行在服务进程内（通过 [AutoAgentService] 拿到无障碍能力），即使切到别的 App 也能继续；
 * 用悬浮控制窗 [AgentOverlay] 提供"停止 / 继续"操作，遇到密码/支付/黑屏界面自动暂停转人工。
 */
object AgentRunner {

    private const val TAG = "MyAgent"

    enum class State { IDLE, RUNNING, NEED_MANUAL, FINISHED, STOPPED, ERROR }

    interface Listener {
        fun onLog(line: String)
        fun onState(state: State)
        // 模型思考（reasoning_content）流式输出回调：begin 开始、delta 逐段追加、end 结束。
        fun onReasoningBegin() {}
        fun onReasoningDelta(chunk: String) {}
        fun onReasoningEnd() {}
    }

    @Volatile private var stopped = true
    @Volatile private var manualResume = false
    @Volatile var state: State = State.IDLE
        private set

    private var scope: CoroutineScope? = null
    private var job: Job? = null
    @Volatile private var currentCall: okhttp3.Call? = null
    private var listener: Listener? = null
    private var overlay: AgentOverlay? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun setListener(l: Listener?) {
        listener = l
    }

    fun clearListener(l: Listener) {
        if (listener === l) listener = null
    }

    private fun log(s: String) {
        listener?.onLog(s)
        overlay?.setHint(s)
    }

    private fun setState(s: State) {
        state = s
        listener?.onState(s)
        overlay?.setState(s)
    }

    fun stop() {
        stopped = true
        manualResume = true
        // 关键：中断当前挂起/阻塞的步骤——取消在飞的 HTTP 请求 + 取消整个协程作用域，
        // 否则循环卡在 takeScreenshot / ChatApi.complete 里时，“停止”仅改标志位无法生效。
        currentCall?.cancel()
        scope?.cancel()
    }

    /** 用户手动处理完敏感界面后点"继续"。 */
    fun resumeManual() {
        if (state == State.NEED_MANUAL) manualResume = true
    }

    /**
     * 启动一轮自动任务。要求传入支持视觉的模型。
     * @param svc 无障碍服务；engineId="adb" 时可为 null（改用内置 ADB 引擎）。
     * @param engineId 引擎："adb" 走 AdbEngine，否则走 AccessibilityEngine（需 svc 非空）。
     */
    fun start(ctx: Context, svc: AutoAgentService?, model: ModelConfig, goal: String, maxSteps: Int, engineId: String = Store.config.agentEngine) {
        if (state == State.RUNNING || state == State.NEED_MANUAL) return
        stopped = false
        manualResume = false
        currentCall = null
        val appCtx = ctx.applicationContext
        val eng: AgentEngine = if (engineId == "adb") {
            val accessibilityFallback = svc?.let { AccessibilityEngine(it) }
            AdbEngine(appCtx, accessibilityFallback)
        } else if (svc != null) AccessibilityEngine(svc)
            else { Log.e(TAG, "start: 非 ADB 引擎但无障碍服务为空"); return }
        // 保险：清除任何历史残留的悬浮窗，避免叠加多个。
        overlay?.let { prev -> mainHandler.post { prev.dismiss() } }
        overlay = AgentOverlay(appCtx).also { it.show() }
        setState(State.RUNNING)
        log("任务开始（${eng.label}）：$goal")
        if (maxSteps < 1) {
            log("步数上限无效，已改为 20")
        }
        val steps = if (maxSteps < 1) 20 else maxSteps

        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = sc
        job = sc.launch {
            try {
                runLoop(eng, model, goal.trim(), steps)
            } catch (ce: CancellationException) {
                log("任务已取消")
            } catch (e: Exception) {
                Log.e(TAG, "runLoop error", e)
                log("出错：${e.message ?: e.javaClass.simpleName}")
                setState(State.ERROR)
            } finally {
                if (state != State.ERROR) setState(if (stopped) State.STOPPED else State.FINISHED)
                finishUI()
            }
        }
    }

    /**
     * 运行时决策提示词：主体完全使用用户配置的“自动操作系统提示词”；
     * 末尾仅追加一段与行为无关、纯技术性的“输出必须是单个 JSON”协议约束——
     * 没有它程序无法解析模型输出（这不是“点图标/open_app”之类的行为指令）。
     */
    private fun decisionPrompt(): String {
        val user = Store.config.systemPromptAgent.trim()
        val fmt = "\n\n【输出格式硬性要求】你的每次回复必须且只能是一个 JSON 对象，" +
            "形如 {\"thought\":\"一句话\",\"action\":\"click|input|swipe|back|home|done\",\"x\":点击像素X,\"y\":点击像素Y,\"text\":\"输入内容\",\"dir\":\"up|down|left|right\"}；" +
            "click/input 必须给出要操作位置的像素坐标 x,y（原点左上角，单位像素）；本任务不使用控件编号，禁止输出 index；" +
            "打开应用请直接用 click 点击桌面上的应用图标，禁止使用 open_app。" +
            "严禁输出 JSON 以外的任何解释、屏幕描述或 markdown 代码块，想说的都写进 thought。"
        return (if (user.isEmpty()) "" else user) + fmt
    }

    private suspend fun runLoop(eng: AgentEngine, model: ModelConfig, goal: String, maxSteps: Int) {
        val history = ArrayList<String>()
        var step = 0
        var lastSig = ""
        var repeat = 0
        var navStreak = 0
        val baseUrl = model.baseUrl.trim()
        val apiKey = model.apiKey.trim()
        val modelId = model.modelId.trim()

        // 等控制面板 moveTaskToBack / 桌面切换完成，避免第一步就把我们自己的控制面板截进图里。
        kotlinx.coroutines.delay(800)

        while (!stopped && step < maxSteps) {
            step++
            Log.d(TAG, "step=$step/$maxSteps begin state=$state")
            // 先暂停/转人工等待（若需要）
            if (state == State.NEED_MANUAL && !awaitManualOrStop()) return
            setState(State.RUNNING)
            overlay?.setStep("第 $step / $maxSteps 步")

            // 1) 敏感界面预检（仅无障碍引擎有控件树可检测，ADB 引擎返回 null 跳过）
            eng.collectSensitive()?.let { reason ->
                log("⚠ $reason")
                if (!waitManual("检测到 $reason\n请在屏幕上手动完成该操作，处理好后点悬浮窗『继续』。")) return
            }

            // 2) 截图：Ok 附图；Black=安全界面→转人工；Failed=截图不可用→仅用控件树继续（不卡住）
            // 截图瞬间临时隐藏悬浮窗（INVISIBLE 不参与屏幕合成，截屏拍不到），避免悬浮窗遮挡模型对屏幕内容的识别。
            overlay?.setHidden(true)
            kotlinx.coroutines.delay(160)
            val cap = try { eng.capture() } finally { overlay?.setHidden(false) }
            val shotAtt: Attachment? = when (cap) {
                is AutoAgentService.Capture.Ok -> cap.att
                is AutoAgentService.Capture.Black -> {
                    log("⚠ 当前界面截屏为黑屏（多为密码/支付等安全界面）")
                    if (!waitManual("当前界面为黑屏/安全界面，无法自动识别。\n请手动完成后点『继续』，或点『停止』结束任务。")) return
                    null
                }
                is AutoAgentService.Capture.Failed -> {
                    log("ℹ 本步无法截图（${cap.reason}），仅依据任务描述判断")
                    null
                }
            }

            // 3) 交给视觉模型决策
            val isDesktop = eng.isDesktop()
            val (sw, sh) = eng.screenSize()
            val prompt = buildPrompt(goal, sw, sh, shotAtt != null, isDesktop, history)
            val msg = SessionMessage(
                role = MsgRole.User,
                text = prompt,
                attachments = mutableListOf<Attachment>().apply { shotAtt?.let { add(it) } }
            )
            log("🤔 正在分析屏幕…")
            val reasoningSb = StringBuilder()
            listener?.onReasoningBegin()
            val raw = ChatApi.complete(
                baseUrl = baseUrl,
                apiKey = apiKey,
                modelId = modelId,
                window = listOf(msg),
                systemPrompt = decisionPrompt(),
                maxTokens = model.outputLimit,
                proxyUrl = Store.config.proxy,
                reasoningWire = model.reasoningEffort,
                reasoningStyle = model.reasoningStyle,
                onReasoning = { r ->
                    reasoningSb.append(r)
                    // 实时流式：逐段推给 Activity 日志，并同步刷新悬浮窗当前思考。
                    listener?.onReasoningDelta(r)
                    overlay?.setHint("🧠 " + reasoningSb.takeLast(60))
                },
                temperature = ChatApi.effectiveTemperature(model.temperature),
                presencePenalty = model.presencePenalty,
                frequencyPenalty = model.frequencyPenalty
            ) { call -> currentCall = call }
            listener?.onReasoningEnd()

            val action = parseAction(raw)
            Log.d(TAG, "step=$step raw=${raw.take(600)}")
            val thought = action.optString("thought")
            if (thought.isNotBlank()) log("💭 $thought")
            if (raw.isBlank()) {
                log("模型未返回决策，重试下一步…")
                history.add("第${step}步：模型空响应")
                continue
            }

            val act = action.optString("action").lowercase()
            Log.d(TAG, "step=$step action=$act xy=${action.optDouble("x", -1.0).toInt()},${action.optDouble("y", -1.0).toInt()}")
            // 循环保护：连续多步重复完全相同的动作（action+index）则判定为模型陷入循环，自动停止，避免“疯狂点同一个按钮”。
            val sig = "$act:${action.optDouble("x", -1.0).toInt()}:${action.optDouble("y", -1.0).toInt()}:${action.optString("app")}:${action.optString("dir")}"
            if (sig == lastSig) repeat++ else { lastSig = sig; repeat = 1 }
            if (repeat >= 3) {
                Log.w(TAG, "loop guard triggered: $sig repeated $repeat")
                log("⚠ 连续 $repeat 次重复相同动作（$act），模型可能陷入循环，已自动停止。建议：把目标写清楚（如“打开抖音”），或改用更强的视觉模型。")
                history.add("第${step}步：⚠ 连续重复 $act，自动停止")
                stopped = true
                return
            }
            // back/home 空转保护：连续导航键（哪怕 back、home 交替）超过 2 次即判定在桌面空转，停止。
            if (act == "back" || act == "home") {
                navStreak++
                if (navStreak >= 2) {
                    Log.w(TAG, "nav guard triggered: back/home streak=$navStreak")
                    log("⚠ 连续按 back/home 疑似在桌面空转，已停止。若要打开 App 请直接说“打开XX”，Agent 会用 open_app。")
                    history.add("第${step}步：⚠ 连续 back/home，自动停止")
                    stopped = true
                    return
                }
            } else {
                navStreak = 0
            }
            when (act) {
                "done" -> {
                    log("✅ 任务完成")
                    history.add("第${step}步：done")
                    return
                }
                "open_app" -> {
                    val app = action.optString("app").ifBlank { action.optString("text") }
                    val ok = eng.openApp(app)
                    log(if (ok) "▶ 打开应用：$app" else "✗ 未能打开应用：$app")
                    history.add("第${step}步：open_app $app -> ${if (ok) "ok" else "fail"}")
                    if (ok) delay(1200)
                }
                "click" -> {
                    val x = action.optDouble("x", -1.0)
                    val y = action.optDouble("y", -1.0)
                    if (x < 0 || y < 0) {
                        log("✗ click 缺少有效坐标 x,y")
                        history.add("第${step}步：click 无坐标")
                    } else {
                        val (px, py) = resolveCoord(x, y, sw, sh)
                        val ok = eng.tapAt(px, py)
                        log(if (ok) "▶ 点击 (${px.toInt()}, ${py.toInt()})" else "✗ 点击失败 (${px.toInt()}, ${py.toInt()})")
                        history.add("第${step}步：click (${px.toInt()},${py.toInt()}) -> ${if (ok) "ok" else "fail"}")
                    }
                }
                "input" -> {
                    val x = action.optDouble("x", -1.0)
                    val y = action.optDouble("y", -1.0)
                    val text = action.optString("text")
                    if (x < 0 || y < 0) {
                        log("✗ input 缺少有效坐标 x,y")
                        history.add("第${step}步：input 无坐标")
                    } else {
                        val (px, py) = resolveCoord(x, y, sw, sh)
                        when (val ir = eng.inputAt(px, py, text)) {
                            is AgentEngine.InputResult.Ok -> {
                                log("▶ 在 (${px.toInt()}, ${py.toInt()}) 输入：$text")
                                history.add("第${step}步：input (${px.toInt()},${py.toInt()}) \"$text\" -> ok")
                            }
                            is AgentEngine.InputResult.FallbackOk -> {
                                log("▶ 中文输入由无障碍兜底完成：$text")
                                history.add("第${step}步：input (${px.toInt()},${py.toInt()}) \"$text\" -> accessibility_fallback_ok")
                            }
                            is AgentEngine.InputResult.NotAscii -> {
                                log("✗ ADB 无法输入中文「$text」——adb input text 仅支持 ASCII，请切到无障碍引擎再输中文")
                                history.add("第${step}步：input 含中文，ADB 不支持(请用无障碍)")
                            }
                            is AgentEngine.InputResult.Failed -> {
                                log("✗ 输入失败 (${px.toInt()}, ${py.toInt()})")
                                history.add("第${step}步：input (${px.toInt()},${py.toInt()}) -> fail")
                            }
                        }
                    }
                }
                "swipe" -> {
                    val dir = action.optString("dir").ifBlank { "up" }
                    val ok = eng.swipe(dir)
                    log(if (ok) "▶ 滑动：$dir" else "✗ 滑动失败")
                    history.add("第${step}步：swipe $dir")
                }
                "back" -> {
                    eng.back(); log("▶ 返回")
                    history.add("第${step}步：back")
                }
                "home" -> {
                    eng.home(); log("▶ 回桌面")
                    history.add("第${step}步：home")
                }
                else -> {
                    log("✗ 未知动作：$act")
                    history.add("第${step}步：未知动作 $act")
                }
            }

            // 拟人化：每步之间随机停顿，模拟观察与思考
            eng.pause(900, 1800)
        }

        Log.d(TAG, "loop exit stopped=$stopped step=$step maxSteps=$maxSteps")
        if (!stopped && step >= maxSteps) {
            log("⏹ 已达最大步数 $maxSteps，停止")
        }
    }

    /** 进入"转人工"状态并阻塞等待：点继续则返回 true，停止/异常则返回 false。 */
    private suspend fun waitManual(message: String): Boolean {
        log("⏸ 暂停，等待你手动处理")
        setState(State.NEED_MANUAL)
        manualResume = false
        overlay?.setHint(message)
        return awaitManualOrStop()
    }

    private suspend fun awaitManualOrStop(): Boolean {
        while (!stopped && !manualResume) delay(250)
        if (stopped) return false
        manualResume = false
        log("▶ 收到继续，恢复自动操作")
        setState(State.RUNNING)
        return true
    }

    private fun finishUI() {
        // 关键：先把引用捕获到局部变量再置空。否则 post 的 lambda 运行时 overlay 已为 null，
        // dismiss 变成空操作、面板永不移除，会造成“每次停止都残留一个悬浮窗”。
        val o = overlay
        overlay = null
        if (o != null) mainHandler.post { o.dismiss() }
        scope?.cancel()
        scope = null
    }

    /** 坐标空间换算：勾选归一化时把 0~1000 映射为真实像素，否则原样返回。 */
    private fun resolveCoord(x: Double, y: Double, w: Int, h: Int): Pair<Float, Float> =
        if (Store.config.agentNormCoord) {
            (x / 1000.0 * w).toFloat() to (y / 1000.0 * h).toFloat()
        } else {
            x.toFloat() to y.toFloat()
        }

    private fun buildPrompt(goal: String, screenW: Int, screenH: Int, hasShot: Boolean, isDesktop: Boolean, history: List<String>): String {
        val sb = StringBuilder()
        sb.append("任务目标：").append(goal).append("\n\n")
        // 最近执行步骤摘要：让模型知道自己做到哪了、避免重复已完成动作；只给最近 6 条短摘要，防止又回到长篇复盘、越写越长不行动。
        if (history.isNotEmpty()) {
            val recent = history.takeLast(6)
            sb.append("已执行步骤（最近 ${recent.size} 步）：\n")
            for (h in recent) sb.append(h).append("\n")
            sb.append("请据此判断当前进度，不要重复上面已成功的动作，直接给出下一步。\n\n")
        }
        // 纯视觉：不再发送控件树/控件列表，避免“截图 vs 控件 index”两套信息互相打架导致模型长篇纠结。
        sb.append(if (hasShot) "屏幕截图见图片。" else "（本界面无法截图，仅依据任务描述与常识判断。）")
        sb.append("屏幕真实分辨率：${screenW} x ${screenH} 像素，坐标原点在左上角。")
        if (isDesktop) sb.append("当前位于手机桌面 Launcher。")
        sb.append("请只观察截图，直接判断要操作的位置并给出像素坐标。")
        sb.append("\n\n⚠️ 现在只输出一个 JSON 对象作为下一步动作，click/input 用像素坐标 x,y；不要输出任何其它文字、解释或屏幕描述。")
        return sb.toString()
    }

    private fun parseAction(raw: String): JSONObject {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start >= 0 && end > start) {
            runCatching { return JSONObject(raw.substring(start, end + 1)) }
        }
        return JSONObject()
    }

    private fun elLabel(e: AutoAgentService.Element): String {
        val t = if (e.text.isNotBlank()) e.text else e.desc
        return if (t.isNotBlank()) "\"${t.take(16)}\"" else e.cls
    }

    // ---- 悬浮控制窗 ----

    /**
     * 运行时常驻的悬浮小窗：紧凑面板显示当前步骤/最近动作，提供『继续』『停止』与『≡ 收起』；
     * 收起后面板变成贴屏幕边缘的半透明小球（可拖动、松手自动吸附边缘），点小球再次展开。
     */
    private class AgentOverlay(private val context: Context) {

        private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        private val density = context.resources.displayMetrics.density
        private fun dp(v: Int) = (v * density).toInt()

        private val screenWidth: Int
            get() = context.resources.displayMetrics.widthPixels
        private val screenHeight: Int
            get() = context.resources.displayMetrics.heightPixels

        private lateinit var panel: LinearLayout
        private lateinit var tvStep: TextView
        private lateinit var tvHint: TextView
        private lateinit var btnResume: Button

        private lateinit var ball: FrameLayout
        private lateinit var tvBall: TextView

        private var panelParams: WindowManager.LayoutParams? = null
        private var ballParams: WindowManager.LayoutParams? = null
        private var attached = false
        private var ballAttached = false
        private var collapsed = false
        private var ballOnLeft = true
        private var ballY = 0

        @SuppressLint("ClickableViewAccessibility")
        fun show() {
            if (attached || ballAttached) return
            try {
                if (Looper.myLooper() == Looper.getMainLooper()) buildPanel() else {
                    val l = java.util.concurrent.CountDownLatch(1)
                    Handler(Looper.getMainLooper()).post { runCatching { buildPanel() }; l.countDown() }
                    l.await()
                }
            } catch (_: Exception) {
            }
        }

        /** 展开态：紧凑控制面板。 */
        private fun buildPanel() {
            val ctx = context
            panel = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#4D202124"))
                setPadding(dp(5), dp(2), dp(5), dp(3))
                // 从无障碍树中隐藏整个悬浮窗，使其不会被 Agent 采集为可点击元素（避免误点自身停止按钮）
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }

            // 顶部行：标题（拖动区）+ 收起按钮
            val topRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            tvStep = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                textSize = 7f
                setTypeface(typeface, Typeface.BOLD)
                text = "自动操作"
                setPadding(0, dp(2), dp(6), 0)
            }
            val lpTitle = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            topRow.addView(tvStep, lpTitle)
            val btnCollapse = Button(ctx).apply {
                text = "≡"
                textSize = 7f
                setPadding(dp(3), 0, dp(3), 0)
                minWidth = dp(13)
                minHeight = 0
                includeFontPadding = false
                background = rounded(0x33FFFFFF)
                setTextColor(Color.WHITE)
                setOnClickListener { collapse() }
            }
            topRow.addView(btnCollapse)

            // 标题行拖动面板
            var dX = 0f
            var dY = 0f
            topRow.setOnTouchListener { _, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> { dX = ev.rawX; dY = ev.rawY; true }
                    MotionEvent.ACTION_MOVE -> {
                        panelParams?.let {
                            it.x += (ev.rawX - dX).toInt()
                            it.y += (ev.rawY - dY).toInt()
                            dX = ev.rawX; dY = ev.rawY
                            runCatching { if (attached) wm.updateViewLayout(panel, it) }
                        }
                        true
                    }
                    else -> false
                }
            }

            tvHint = TextView(ctx).apply {
                setTextColor(Color.parseColor("#DDDDDD"))
                textSize = 6.5f
                maxLines = 2
                width = dp(88)
                setPadding(0, dp(2), 0, dp(3))
            }

            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            btnResume = Button(ctx).apply {
                text = "继续"
                textSize = 6.5f
                isEnabled = false
                alpha = 0.4f
                setPadding(dp(3), 0, dp(3), 0)
                minWidth = 0
                minHeight = 0
                includeFontPadding = false
                background = rounded(0x33FFFFFF)
                setTextColor(Color.WHITE)
                setOnClickListener { AgentRunner.resumeManual() }
            }
            val btnStop = Button(ctx).apply {
                text = "停止"
                textSize = 6.5f
                setPadding(dp(3), 0, dp(3), 0)
                minWidth = 0
                minHeight = 0
                includeFontPadding = false
                background = rounded(0x33FFFFFF)
                setTextColor(Color.WHITE)
                setOnClickListener { AgentRunner.stop() }
            }
            val lpBtn = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            }
            row.addView(btnResume, lpBtn)
            row.addView(btnStop, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            panel.addView(topRow)
            panel.addView(tvHint)
            panel.addView(row)

            val p = baseParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dp(8)
                y = dp(80)
            }
            panelParams = p
            runCatching { wm.addView(panel, p); attached = true }
        }

        /** 收起：面板藏起，变成贴屏幕边缘的小球。 */
        private fun collapse() {
            if (collapsed) return
            runCatching { if (attached) wm.removeView(panel) }
            attached = false
            val p = panelParams
            if (p != null) {
                ballOnLeft = (p.x + dp(45)) < screenWidth / 2
                ballY = p.y.coerceIn(dp(60), screenHeight - dp(160))
            }
            buildBall()
        }

        /** 收起态：贴边半透明小球，点它展开，拖动后自动吸附左右边缘。 */
        private fun buildBall() {
            if (ballAttached) return
            val ctx = context
            ball = FrameLayout(ctx).apply {
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            tvBall = TextView(ctx).apply {
                text = "🤖"
                textSize = 8.5f
                gravity = Gravity.CENTER
            }
            val size = dp(22)
            ball.addView(tvBall, FrameLayout.LayoutParams(size, size))
            ball.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x4D202124.toInt())
            }
            ball.layoutParams = android.view.ViewGroup.LayoutParams(size, size)

            var sx = 0f
            var sy = 0f
            var moved = false
            ball.setOnTouchListener { _, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> { sx = ev.rawX; sy = ev.rawY; moved = false; true }
                    MotionEvent.ACTION_MOVE -> {
                        if (kotlin.math.abs(ev.rawX - sx) > dp(4) || kotlin.math.abs(ev.rawY - sy) > dp(4)) moved = true
                        ballParams?.let {
                            it.x += (ev.rawX - sx).toInt()
                            it.y += (ev.rawY - sy).toInt()
                            sx = ev.rawX; sy = ev.rawY
                            runCatching { if (ballAttached) wm.updateViewLayout(ball, it) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) expand()
                        else snapToEdge()
                        true
                    }
                    else -> false
                }
            }

            val p = baseParams(size, size).apply {
                alpha = 0.6f
                gravity = Gravity.TOP or Gravity.START
            }
            ballParams = p
            positionBall()
            runCatching { wm.addView(ball, p); ballAttached = true }
            collapsed = true
            syncBallEmoji()
        }

        private fun positionBall() {
            val p = ballParams ?: return
            p.x = if (ballOnLeft) 0 else screenWidth - dp(22)
            p.y = ballY.coerceIn(dp(40), screenHeight - dp(120))
        }

        /** 松手后吸附到最近的左/右边缘。 */
        private fun snapToEdge() {
            val p = ballParams ?: return
            val cx = p.x + dp(11)
            ballOnLeft = cx < screenWidth / 2
            ballY = p.y
            positionBall()
            runCatching { if (ballAttached) wm.updateViewLayout(ball, p) }
        }

        /** 点小球：展开面板，回到收起前的位置。 */
        private fun expand() {
            runCatching { if (ballAttached) wm.removeView(ball) }
            ballAttached = false
            collapsed = false
            val p = panelParams ?: return
            val size = dp(22)
            p.x = (if (ballOnLeft) size / 2 else screenWidth - size - size / 2).coerceAtLeast(0)
            p.y = ballY.coerceIn(dp(40), screenHeight - dp(240))
            runCatching { wm.addView(panel, p); attached = true }
        }

        private fun rounded(color: Int) = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(color)
        }

        private fun baseParams(w: Int, h: Int) = WindowManager.LayoutParams(
            w, h,
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        private fun syncBallEmoji() {
            if (!::tvBall.isInitialized) return
            tvBall.text = when (state) {
                State.NEED_MANUAL -> "✋"
                State.FINISHED -> "✅"
                State.STOPPED -> "⏹"
                State.ERROR -> "❌"
                else -> "🤖"
            }
        }

        fun setState(s: AgentRunner.State) = post {
            btnResume.isEnabled = s == AgentRunner.State.NEED_MANUAL
            btnResume.alpha = if (btnResume.isEnabled) 1f else 0.4f
            tvStep.text = when (s) {
                AgentRunner.State.RUNNING -> "运行中"
                AgentRunner.State.NEED_MANUAL -> "⏸ 请手动处理"
                AgentRunner.State.FINISHED -> "✅ 已完成"
                AgentRunner.State.STOPPED -> "⏹ 已停止"
                AgentRunner.State.ERROR -> "❌ 出错"
                else -> "自动操作"
            }
            syncBallEmoji()
        }

        /** 截图时临时隐藏悬浮窗（INVISIBLE 不参与屏幕合成，截屏拍不到它），避免遮挡模型识别。 */
        fun setHidden(hidden: Boolean) = post {
            val v = if (hidden) android.view.View.INVISIBLE else android.view.View.VISIBLE
            if (::panel.isInitialized) panel.visibility = v
            if (::ball.isInitialized) ball.visibility = v
        }

        fun setHint(s: String) = post { tvHint.text = s }
        fun setStep(s: String) = post { tvStep.text = s }

        fun dismiss() {
            post {
                runCatching { if (::panel.isInitialized && panel.parent != null) wm.removeView(panel) }
                attached = false
                runCatching { if (::ball.isInitialized && ball.parent != null) wm.removeView(ball) }
                ballAttached = false
            }
        }

        private fun post(block: () -> Unit) {
            if (!::panel.isInitialized) return
            if (Looper.myLooper() == Looper.getMainLooper()) runCatching { block() }
            else Handler(Looper.getMainLooper()).post { runCatching { block() } }
        }
    }
}
