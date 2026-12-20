package com.example.myai.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.example.myai.adb.AdbManager
import com.example.myai.data.Attachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.random.Random

/**
 * 自动操作"引擎"抽象：把"感知（截图/控件）+ 执行（点击/输入/滑动/按键）"两条实现统一成同一接口，
 * 让 [AgentRunner] 的循环与具体驱动方式无关。
 *  - [AccessibilityEngine]：无障碍，读控件树 + takeScreenshot 截屏 + dispatchGesture 手势。
 *  - [AdbEngine]：内置 ADB，exec-out screencap 截屏（仅内存，不落盘）+ shell input 操作，
 *    在 ColorOS/MTK 上更稳且无需开无障碍；代价是看不到控件树（纯视觉）。ASCII 走 ADB，
 *    非 ASCII 仅在无障碍服务可用时交给无障碍兜底输入。
 */
interface AgentEngine {
    val label: String

    /** 截屏结果（复用 AutoAgentService.Capture 三态，便于上层黑屏/失败处理一致）。 */
    suspend fun capture(): AutoAgentService.Capture

    /** 模型坐标空间的真实分辨率。 */
    fun screenSize(): Pair<Int, Int>

    /** 敏感界面预检（密码/验证码框）。无障碍引擎读控件树检测；ADB 无控件树返回 null。 */
    fun collectSensitive(): String?

    /** 当前是否位于桌面 Launcher（用于给模型提示）。ADB 引擎无前台包名信息，返回 false。 */
    fun isDesktop(): Boolean

    suspend fun tapAt(x: Float, y: Float): Boolean
    suspend fun inputAt(x: Float, y: Float, text: String): InputResult
    suspend fun swipe(dir: String): Boolean
    suspend fun back(): Boolean
    suspend fun home(): Boolean
    suspend fun openApp(query: String): Boolean
    suspend fun pause(minMs: Long, maxMs: Long)

    /** 文本输入结果：成功 / 无障碍兜底成功 / 含非 ASCII 且无兜底 / 失败。 */
    sealed class InputResult {
        object Ok : InputResult()
        object FallbackOk : InputResult()
        object NotAscii : InputResult()
        object Failed : InputResult()
    }
}

/** 把无障碍服务 [AutoAgentService] 适配为 [AgentEngine]。 */
class AccessibilityEngine(private val svc: AutoAgentService) : AgentEngine {
    override val label = "无障碍"
    override suspend fun capture() = svc.capture()
    override fun screenSize() = svc.screenSize()
    override fun collectSensitive(): String? = svc.detectSensitive(svc.collectElements())
    override fun isDesktop(): Boolean = svc.isLauncher(svc.foregroundPackage())
    override suspend fun tapAt(x: Float, y: Float) = svc.tapAt(x, y)
    override suspend fun inputAt(x: Float, y: Float, text: String): AgentEngine.InputResult =
        if (svc.inputAt(x, y, text)) AgentEngine.InputResult.Ok else AgentEngine.InputResult.Failed
    override suspend fun swipe(dir: String) = svc.swipe(dir)
    override suspend fun back() = svc.pressBack()
    override suspend fun home() = svc.pressHome()
    override suspend fun openApp(query: String) = svc.openApp(query)
    override suspend fun pause(minMs: Long, maxMs: Long) = svc.humanPause(minMs, maxMs)
}

/** 内置 ADB 适配为 [AgentEngine]。所有 shell 调用是阻塞网络，统一放 IO 线程。 */
class AdbEngine(
    private val context: Context,
    private val fallback: AccessibilityEngine? = null
) : AgentEngine {
    override val label = "ADB"
    private val screenshotMaxEdge = 1280
    @Volatile private var sizeCache: Pair<Int, Int>? = null

    override suspend fun capture(): AutoAgentService.Capture {
        val png = withContext(Dispatchers.IO) { AdbManager.screencapPng() }
            ?: return AutoAgentService.Capture.Failed("ADB 截屏失败（连接可能已断开或 adbd 拒绝）")
        return withContext(Dispatchers.IO) {
            val bmp = BitmapFactory.decodeByteArray(png, 0, png.size)
                ?: return@withContext AutoAgentService.Capture.Failed("截屏数据解码失败")
            try {
                val maxEdge = maxOf(bmp.width, bmp.height)
                val scaled = if (maxEdge > screenshotMaxEdge) {
                    val r = screenshotMaxEdge.toFloat() / maxEdge
                    Bitmap.createScaledBitmap(
                        bmp, (bmp.width * r).toInt().coerceAtLeast(1),
                        (bmp.height * r).toInt().coerceAtLeast(1), true
                    )
                } else bmp
                if (isMostlyBlack(scaled)) {
                    if (scaled !== bmp) runCatching { scaled.recycle() }
                    AutoAgentService.Capture.Black
                } else {
                    val baos = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 72, baos)
                    if (scaled !== bmp) runCatching { scaled.recycle() }
                    val bytes = baos.toByteArray()
                    AutoAgentService.Capture.Ok(
                        Attachment(
                            fileName = "screen.jpg",
                            size = bytes.size.toLong(),
                            isImage = true,
                            mediaType = "image/jpeg",
                            base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                        )
                    )
                }
            } finally {
                runCatching { bmp.recycle() }
            }
        }
    }

    override fun screenSize(): Pair<Int, Int> {
        sizeCache?.let { return it }
        val adb = AdbManager.screenSize()
        if (adb != null) { sizeCache = adb; return adb }
        val m = context.resources.displayMetrics
        return m.widthPixels to m.heightPixels
    }

    override fun collectSensitive(): String? = null // ADB 无控件树
    override fun isDesktop(): Boolean = false

    override suspend fun tapAt(x: Float, y: Float): Boolean = withContext(Dispatchers.IO) {
        val (w, h) = screenSize()
        AdbManager.inputTap(
            x.coerceIn(0f, w - 1f).toInt(), y.coerceIn(0f, h - 1f).toInt()
        )
    }

    override suspend fun inputAt(x: Float, y: Float, text: String): AgentEngine.InputResult =
        withContext(Dispatchers.IO) {
            if (text.isEmpty()) return@withContext AgentEngine.InputResult.Ok
            if (text.any { it.code > 127 }) {
                val fb = fallback ?: return@withContext AgentEngine.InputResult.NotAscii
                val result = fb.inputAt(x, y, text)
                return@withContext if (result == AgentEngine.InputResult.Ok) {
                    AgentEngine.InputResult.FallbackOk
                } else {
                    result
                }
            }
            val (w, h) = screenSize()
            AdbManager.inputTap(x.coerceIn(0f, w - 1f).toInt(), y.coerceIn(0f, h - 1f).toInt())
            delay(Random.nextLong(120, 280))
            if (AdbManager.inputTextAscii(text)) AgentEngine.InputResult.Ok
            else AgentEngine.InputResult.Failed
        }

    override suspend fun swipe(dir: String): Boolean = withContext(Dispatchers.IO) {
        val (w, h) = screenSize()
        val dur = Random.nextInt(320, 520)
        when (dir.lowercase()) {
            "left" -> AdbManager.inputSwipe((w * 0.80f).toInt(), (h * 0.5f).toInt(), (w * 0.20f).toInt(), (h * 0.5f).toInt(), dur)
            "right" -> AdbManager.inputSwipe((w * 0.20f).toInt(), (h * 0.5f).toInt(), (w * 0.80f).toInt(), (h * 0.5f).toInt(), dur)
            "down" -> AdbManager.inputSwipe((w * 0.5f).toInt(), (h * 0.35f).toInt(), (w * 0.5f).toInt(), (h * 0.68f).toInt(), dur)
            else -> AdbManager.inputSwipe((w * 0.5f).toInt(), (h * 0.68f).toInt(), (w * 0.5f).toInt(), (h * 0.35f).toInt(), dur)
        }
    }

    override suspend fun back(): Boolean = withContext(Dispatchers.IO) { AdbManager.inputKey(4) }
    override suspend fun home(): Boolean = withContext(Dispatchers.IO) { AdbManager.inputKey(3) }

    override suspend fun openApp(query: String): Boolean = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext false
        val pm = context.packageManager
        val apps = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        val ql = q.lowercase()
        val target = apps.firstOrNull { it.packageName.equals(q, true) }
            ?: apps.firstOrNull { it.packageName.lowercase().contains(ql) }
            ?: apps.firstOrNull {
                runCatching { pm.getApplicationLabel(it).toString().lowercase().contains(ql) }.getOrDefault(false)
            }
            ?: return@withContext false
        val launch = pm.getLaunchIntentForPackage(target.packageName) ?: return@withContext false
        val comp = launch.component ?: return@withContext false
        AdbManager.runShell("am start -n ${comp.packageName}/${comp.className}")
        true
    }

    override suspend fun pause(minMs: Long, maxMs: Long) =
        delay(Random.nextLong(minMs, maxMs + 1))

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
        return sum.toDouble() / count < 12 && nonBlack.toDouble() / count < 0.01
    }
}
