package com.example.myai.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.myai.data.Attachment
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.random.Random

/**
 * 无障碍自动操作服务（手机端 agent 的"眼睛和手"）。
 *
 * 能力：
 *  - 读取当前屏幕的可交互控件树（点击框/输入框），带稳定索引，供视觉模型决策；
 *  - 拟人化操作：点击在控件范围内抖动取点、GestureDescription 曲线滑动、逐段输入文本并带随机停顿；
 *  - 屏幕截图（takeScreenshot，Android 11+）→ 压缩为 base64，交给视觉模型；
 *  - 敏感界面检测：出现密码/验证码输入框即上报，交由上层停下来转人工。
 *
 * 本服务不做任何"注入/后台"操作，只模拟用户在应用层的可见交互。
 */
class AutoAgentService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoAgentService? = null
            private set

        /** 单屏最多采集的可交互元素数量，避免控件爆炸拖垮 token。 */
        private const val MAX_ELEMENTS = 80

        /** 截图送模型前的最长边像素，兼顾识别效果与体积。 */
        private const val SCREENSHOT_MAX_EDGE = 1280

        // takeScreenshot 合成错误码（非系统定义，用于区分异常/空图）
        private const val CODE_EXCEPTION = -2
        private const val CODE_NULL_BMP = -3
        // AccessibilityService 定义的 takeScreenshot 错误码值（API 30）
        private const val ERR_INTERVAL = 1
        private const val ERR_INVALID_DISPLAY = 2
        private const val ERR_INVALID_SERVICE = 3
        private const val ERR_INVALID_WINDOW = 4
        private const val ERR_SECURE_WINDOW = 5
    }

    /** 采集控件时缓存下来的节点引用，按 index 对应，供输入框定位/取值。 */
    private val cachedNodes = ArrayList<AccessibilityNodeInfo>()

    private val gestureBusy = AtomicBoolean(false)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // 兜底：即使 xml flags 被系统裁剪，这里再确保能读取多窗口内容
        runCatching {
            serviceInfo?.let { si ->
                si.flags = si.flags or
                    0x00000004 /* flagRetrieveInteractiveWindows */ or
                    0x00000020 /* flagIncludeNotImportantViews */
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        cachedNodes.clear()
        super.onDestroy()
    }

    // ---- 控件采集 ----

    /** 一个可交互元素的结构化描述，index 为本轮采集内稳定编号。 */
    data class Element(
        val index: Int,
        val node: AccessibilityNodeInfo,
        val text: String,
        val desc: String,
        val cls: String,
        val id: String,
        val bounds: Rect,
        val editable: Boolean,
        val clickable: Boolean,
        val enabled: Boolean,
        val password: Boolean
    )

    /** 遍历当前所有活动窗口，采集可点击/可编辑控件；同时刷新缓存节点表。 */
    fun collectElements(): List<Element> {
        cachedNodes.clear()
        val out = ArrayList<Element>()
        val windows: List<AccessibilityWindowInfo> = runCatching { windows ?: emptyList() }.getOrDefault(emptyList())
        val roots = ArrayList<AccessibilityNodeInfo>()
        for (w in windows) {
            if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            val root = runCatching { w.root }.getOrNull() ?: continue
            // 关键：跳过本 App 自己的窗口（控制面板/悬浮控制窗），避免 Agent 误采并点击自身的"停止/继续"按钮而自杀。
            val pkg = runCatching { root.packageName?.toString() }.getOrNull()
            if (pkg == packageName) continue
            roots.add(root)
        }
        if (roots.isEmpty()) runCatching { rootInActiveWindow }.getOrNull()?.let { r ->
            val pkg = runCatching { r.packageName?.toString() }.getOrNull()
            if (pkg != packageName) roots.add(r)
        }

        for (root in roots) walk(root, out)
        return out
    }

    private fun walk(node: AccessibilityNodeInfo?, out: ArrayList<Element>) {
        if (node == null || out.size >= MAX_ELEMENTS) return
        val editable = runCatching { node.isEditable }.getOrDefault(false) ||
            node.className?.toString()?.contains("EditText") == true
        val clickable = node.isClickable || node.isLongClickable
        if ((editable || clickable) && out.size < MAX_ELEMENTS) {
            val b = Rect()
            runCatching { node.getBoundsInScreen(b) }
            val element = Element(
                index = out.size,
                node = node,
                text = node.text?.toString()?.take(80) ?: "",
                desc = node.contentDescription?.toString()?.take(80) ?: "",
                cls = node.className?.toString()?.substringAfterLast('.') ?: "",
                id = node.viewIdResourceName?.substringAfterLast('/') ?: "",
                bounds = b,
                editable = editable,
                clickable = clickable,
                enabled = node.isEnabled,
                password = isPasswordNode(node)
            )
            out.add(element)
            cachedNodes.add(node)
        }
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull()
            walk(child, out)
        }
    }

    /** 供上层拼提示词：每行一个可交互元素。 */
    fun describeElements(list: List<Element>): String {
        if (list.isEmpty()) return "(未采集到可交互控件)"
        val sb = StringBuilder()
        for (e in list) {
            val label = when {
                e.text.isNotBlank() -> "text=\"${e.text}\""
                e.desc.isNotBlank() -> "desc=\"${e.desc}\""
                else -> "(无文本)"
            }
            sb.append("[${e.index}] ${e.cls}")
            if (e.id.isNotBlank()) sb.append(" id=").append(e.id)
            sb.append(" ").append(label)
            if (e.password) sb.append(" [密码/验证码输入框]")
            if (!e.enabled) sb.append(" [禁用]")
            if (e.editable) sb.append(" [可输入]")
            if (e.clickable) sb.append(" [可点击]")
            sb.append(" 坐标=").append(e.bounds.toShortString()).append('\n')
        }
        return sb.toString().trimEnd()
    }

    /** 前台包名（用于日志与安全判断）。 */
    fun foregroundPackage(): String? =
        runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()

    /** 判断某包名是否为桌面 Launcher（用于告诉模型"你在桌面，直接用 open_app"）。 */
    fun isLauncher(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val p = pkg.lowercase()
        return p.contains("launcher") || p.contains("home") || p.contains("desktop") ||
            p.contains("bubble") || p == "com.miui.home" ||
            p.startsWith("com.coloros.launcher") || p.startsWith("com.oplus.launcher") ||
            p.startsWith("com.oplus.desktop") || p.startsWith("com.huawei.android.launcher") ||
            p.startsWith("com.sec.android.app.launcher")
    }

    // ---- 操作（均为拟人化，失败返回 false）----

    /** 点击第 index 个元素：优先在控件内抖动取点做真实手势，回退到 ACTION_CLICK。 */
    suspend fun clickElement(e: Element): Boolean {
        if (!e.bounds.isEmpty) {
            val (x, y) = jitterPoint(e.bounds)
            if (dispatchTap(x, y)) return true
        }
        return runCatching {
            e.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
    }

    /** 纯视觉：按真实屏幕像素坐标点击（坐标会 clamp 到屏幕范围内）。 */
    suspend fun tapAt(x: Float, y: Float): Boolean {
        val m = resources.displayMetrics
        val cx = x.coerceIn(0f, m.widthPixels - 1f)
        val cy = y.coerceIn(0f, m.heightPixels - 1f)
        return dispatchTap(cx, cy)
    }

    /** 纯视觉：先按坐标点按聚焦输入框，再对当前焦点输入框写入文本。 */
    suspend fun inputAt(x: Float, y: Float, text: String): Boolean {
        tapAt(x, y)
        humanPause(150, 320)
        val node = runCatching { rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            ?: runCatching { rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY) }.getOrNull()
        if (node == null) return false
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        return setText(node, text)
    }

    /** 真实屏幕像素尺寸（供模型按绝对坐标输出）。 */
    fun screenSize(): Pair<Int, Int> {
        val m = resources.displayMetrics
        return m.widthPixels to m.heightPixels
    }

    /** 往输入框写文字：拟人化逐段追加，带随机停顿；至少保证最终整段写入。 */
    suspend fun inputText(e: Element, text: String): Boolean {
        if (!e.bounds.isEmpty) {
            val (x, y) = jitterPoint(e.bounds)
            dispatchTap(x, y) // 先聚焦点按
            humanPause(120, 260)
        }
        runCatching { e.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }

        if (text.isEmpty()) {
            return runCatching {
                val a = android.os.Bundle()
                a.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                e.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, a)
            }.getOrDefault(false)
        }

        // 拟人化：分 2~5 段渐进写入，模拟打字而非一次性粘贴
        val seg = Random.nextInt(2, 6)
        var last = 0
        while (last < text.length) {
            val next = minOf(text.length, last + (text.length - last) / maxOf(1, seg) + 1)
            last = next
            val ok = setText(e.node, text.substring(0, last))
            if (!ok) break
            humanPause(60, 180)
        }
        // 兜底确保最终完整
        return setText(e.node, text) || last >= text.length
    }

    private fun setText(node: AccessibilityNodeInfo, value: String): Boolean = runCatching {
        val a = android.os.Bundle()
        a.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, a)
    }.getOrDefault(false)

    /**
     * 滑动，支持四向（dir 指手指滑动方向）：
     *  up=手指从下往上（内容上滚，看下方）；down=内容下滚；
     *  left=手指从右往左（翻页/切标签到右侧内容）；right=从左侧内容翻回。
     */
    suspend fun swipe(dir: String): Boolean {
        val m = resources.displayMetrics
        val w = m.widthPixels
        val h = m.heightPixels
        val dur = Random.nextLong(320, 520)
        return when (dir.lowercase()) {
            // 水平：在中部高度横扫，避开状态栏/导航栏
            "left" -> dispatchSwipe(w * 0.80f, h * 0.5f, w * 0.20f, h * 0.5f, dur)
            "right" -> dispatchSwipe(w * 0.20f, h * 0.5f, w * 0.80f, h * 0.5f, dur)
            "down" -> dispatchSwipe(w * 0.5f, h * 0.35f, w * 0.5f, h * 0.68f, dur)
            else /* up */ -> dispatchSwipe(w * 0.5f, h * 0.68f, w * 0.5f, h * 0.35f, dur)
        }
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /** 按名称或包名启动应用。 */
    fun openApp(query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return false
        val pm = packageManager
        val apps = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        val ql = q.lowercase()
        val target = apps.firstOrNull { it.packageName.equals(q, true) }
            ?: apps.firstOrNull { it.packageName.lowercase().contains(ql) }
            ?: apps.firstOrNull {
                runCatching { pm.getApplicationLabel(it).toString() }
                    .getOrDefault("").lowercase().contains(ql)
            }
            ?: return false
        val launch = pm.getLaunchIntentForPackage(target.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { startActivity(launch); true }.getOrDefault(false)
    }

    // ---- 截图（Android 11+）----

    /** 截图结果：Ok=可用图；Black=截到但全黑(安全界面)；Failed=无法截图（reason 说明具体原因）。 */
    sealed class Capture {
        class Ok(val att: Attachment) : Capture()
        object Black : Capture()
        class Failed(val reason: String) : Capture()
    }

    /** takeScreenshot 内部结果：Ok=位图；Err=系统错误码（或合成码）。 */
    private sealed class Shot {
        class Ok(val bmp: Bitmap) : Shot()
        class Err(val code: Int) : Shot()
    }

    /** 截屏并压缩为 base64；区分"安全黑屏"与"截图不可用"，并把系统错误码透出便于定位。 */
    suspend fun capture(): Capture {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return Capture.Failed("系统低于 Android 11，不支持无障碍截屏")
        var attempt = 0
        while (attempt < 2) {
            attempt++
            // takeScreenshot 在部分 ROM 要求主线程发起；加超时兜底防永久挂起。
            val shot = withTimeoutOrNull(4000) { takeScreenshotResult() }
            when {
                shot == null -> return Capture.Failed("截屏超时（可能被系统截屏确认框阻塞）")
                shot is Shot.Err -> {
                    val code = shot.code
                    // 系统限流：稍等重试一次
                    if (code == ERR_INTERVAL && attempt < 2) {
                        kotlinx.coroutines.delay(1200)
                        continue
                    }
                    Log.w("MyAgent", "takeScreenshot failed code=$code (${screenshotErrorName(code)})")
                    return Capture.Failed(screenshotErrorName(code))
                }
                shot is Shot.Ok -> {
                    val bmp = shot.bmp
                    return try {
                        val maxEdge = maxOf(bmp.width, bmp.height)
                        val scaled = if (maxEdge > SCREENSHOT_MAX_EDGE) {
                            val r = SCREENSHOT_MAX_EDGE.toFloat() / maxEdge
                            Bitmap.createScaledBitmap(bmp, (bmp.width * r).toInt().coerceAtLeast(1), (bmp.height * r).toInt().coerceAtLeast(1), true)
                        } else bmp
                        if (isMostlyBlack(scaled)) return Capture.Black
                        val baos = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 72, baos)
                        val bytes = baos.toByteArray()
                        Capture.Ok(
                            Attachment(
                                fileName = "screen.jpg",
                                size = bytes.size.toLong(),
                                isImage = true,
                                mediaType = "image/jpeg",
                                base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                            )
                        )
                    } finally {
                        runCatching { bmp.recycle() }
                    }
                }
            }
        }
        return Capture.Failed("截屏失败")
    }

    /**
     * 只取原始位图（不压缩、不转 base64）：「屏幕提问」要在这张图上裁圈选区域。
     * 返回 null = 无障碍截屏不可用（系统低于 11 / 安全窗口 / 被限流）。
     */
    suspend fun captureRaw(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val shot = withTimeoutOrNull(4000) { takeScreenshotResult() }
        return (shot as? Shot.Ok)?.bmp
    }

    private suspend fun takeScreenshotResult(): Shot = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    android.view.Display.DEFAULT_DISPLAY,
                    ContextCompat.getMainExecutor(this@AutoAgentService),
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val bmp = runCatching {
                                val hwBuffer = screenshot.hardwareBuffer
                                val wrapped = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                                // 先转成软件位图再用，最后才释放硬件缓冲（提前 close 会得到空/全黑图）
                                val software = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                                wrapped?.recycle()
                                hwBuffer.close()
                                software
                            }.getOrNull()
                            if (cont.isActive) cont.resume(if (bmp != null) Shot.Ok(bmp) else Shot.Err(CODE_NULL_BMP))
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(Shot.Err(errorCode))
                        }
                    }
                )
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(Shot.Err(CODE_EXCEPTION))
            }
        }
    }

    private fun screenshotErrorName(code: Int): String = when (code) {
        ERR_INTERVAL -> "截屏太频繁（系统限流）"
        ERR_INVALID_DISPLAY -> "无效显示器"
        ERR_INVALID_SERVICE -> "无障碍服务未就绪，或系统未授予截屏权限（需在弹窗点“允许”）"
        ERR_INVALID_WINDOW -> "当前无可截屏窗口"
        ERR_SECURE_WINDOW -> "安全窗口，系统禁止截屏"
        CODE_EXCEPTION -> "调用 takeScreenshot 抛异常（该 ROM 可能不支持无障碍截屏）"
        CODE_NULL_BMP -> "截屏返回空图像"
        else -> "截屏错误码 $code"
    }

    private fun isMostlyBlack(bmp: Bitmap): Boolean {
        val step = maxOf(1, minOf(bmp.width, bmp.height) / 48)
        var sum = 0L
        var count = 0
        var nonBlack = 0
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val c = bmp.getPixel(x, y)
                val lum = (((c shr 16) and 0xff) + ((c shr 8) and 0xff) + (c and 0xff)) / 3
                sum += lum
                count++
                if (lum > 24) nonBlack++
                x += step
            }
            y += step
        }
        if (count == 0) return true
        val mean = sum.toDouble() / count
        // 平均极暗且几乎没有亮点 → 判定为安全黑屏
        return mean < 12 && nonBlack.toDouble() / count < 0.01
    }

    // ---- 拟人化手势底层 ----

    private fun jitterPoint(r: Rect): Pair<Float, Float> {
        val insetX = (r.width() * 0.18f).toInt().coerceAtMost(maxOf(0, r.width() / 2 - 1))
        val insetY = (r.height() * 0.18f).toInt().coerceAtMost(maxOf(0, r.height() / 2 - 1))
        val cx = r.centerX()
        val cy = r.centerY()
        val x = cx + Random.nextInt(-insetX, insetX + 1)
        val y = cy + Random.nextInt(-insetY, insetY + 1)
        return x.toFloat() to y.toFloat()
    }

    private suspend fun dispatchTap(x: Float, y: Float): Boolean = suspendCancellableCoroutine { cont ->
        val dx = Random.nextFloat() * 3f - 1.5f
        val dy = Random.nextFloat() * 3f - 1.5f
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + dx, y + dy)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, Random.nextLong(55, 130))
        val started = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            },
            null
        )
        if (!started && cont.isActive) cont.resume(false)
    }

    private suspend fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean =
        suspendCancellableCoroutine { cont ->
            val midX = (x1 + x2) / 2f + Random.nextFloat() * 40f - 20f
            val midY = (y1 + y2) / 2f
            val path = Path().apply {
                moveTo(x1, y1)
                quadTo(midX, midY, x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
            val started = dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!started && cont.isActive) cont.resume(false)
        }

    // ---- 工具 ----

    suspend fun humanPause(minMs: Long, maxMs: Long) {
        val d = Random.nextLong(minMs, maxMs + 1)
        try {
            kotlinx.coroutines.delay(d)
        } catch (_: Exception) {
        }
    }

    /** 随机停顿 100~280ms。 */
    suspend fun microPause() = humanPause(100, 280)

    /** 判定是否密码/验证码输入框：优先用 API 33 的 isPassword，低版本退化到类名线索。 */
    private fun isPasswordNode(node: AccessibilityNodeInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (runCatching { node.isPassword }.getOrDefault(false)) return true
        }
        val cls = node.className?.toString()?.lowercase() ?: ""
        val desc = (node.viewIdResourceName ?: "").lowercase()
        return cls.contains("password") || desc.contains("password") || desc.contains("pwd")
    }

    /** 检测当前屏幕是否出现敏感输入（密码/验证码框）。返回原因或 null。 */
    fun detectSensitive(list: List<Element>): String? {
        list.firstOrNull { it.editable && it.password }?.let {
            return "检测到密码/验证码输入框（${if (it.id.isNotBlank()) it.id else it.cls}）"
        }
        return null
    }
}
