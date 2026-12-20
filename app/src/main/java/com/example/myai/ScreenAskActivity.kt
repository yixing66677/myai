package com.example.myai

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.example.myai.databinding.ActivityScreenAskBinding
import com.example.myai.ui.ScreenAskView
import java.io.File

/**
 * 屏幕提问：把刚截下来的整屏铺满，让用户圈/拉出一块，再在底部输入问题，✓ 发送、✕ 放弃。
 *
 * 三种模式由悬浮球选好带进来（[ScreenAskView.MODE_FULL] / [MODE_RECT] / [MODE_CIRCLE]）。
 * 确认后只把选中的那块裁出来存成 JPEG，连同问题一起回主界面走正常的图片附件流程——
 * 这样 OCR、多模态、token 计费全都不用另写一套。
 */
class ScreenAskActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE = "ask_image_path"
        const val EXTRA_MODE = "ask_mode"
        private const val MAX_EDGE = 1560
    }

    private lateinit var b: ActivityScreenAskBinding
    private var source: Bitmap? = null
    private var currentMode = ScreenAskView.MODE_RECT
    /** 选区还没确认时先记下来，输入框里改字不影响它 */
    private var selRect = RectF()
    private var selPath: Path? = null
    private var sent = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.example.myai.util.ThemeHelper.apply()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        b = ActivityScreenAskBinding.inflate(layoutInflater)
        setContentView(b.root)

        currentMode = intent.getStringExtra(EXTRA_MODE) ?: ScreenAskView.MODE_RECT
        val path = intent.getStringExtra(EXTRA_IMAGE)
        val bmp = if (path != null) runCatching { BitmapFactory.decodeFile(path) }.getOrNull() else null
        if (bmp == null) {
            Toast.makeText(this, "截图读取失败，请重试", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        source = bmp
        cleanupOldShots(path)

        b.tvAskHint.text = when (currentMode) {
            ScreenAskView.MODE_FULL -> "整屏提问，直接在下面输入问题"
            ScreenAskView.MODE_CIRCLE -> "用手指圈住要问的内容"
            else -> "拉一个框，圈住要问的内容"
        }

        b.askView.mode = currentMode
        b.askView.bitmap = bmp
        b.askView.onSelected = { rect, p ->
            selRect.set(rect)
            selPath = p
            showInputBar()
        }

        if (currentMode == ScreenAskView.MODE_FULL) {
            // 全屏提问不需要动手，选区就是整屏，直接亮输入条
            selRect.set(0f, 0f, 1f, 1f)
            selPath = null
            b.askView.post { showInputBar() }
        }

        b.btnAskSend.setOnClickListener { send() }
        b.btnAskCancel.setOnClickListener { finish() }

        ViewCompat.setOnApplyWindowInsetsListener(b.askRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            (b.llAskInput.layoutParams as FrameLayout.LayoutParams).let { lp ->
                lp.bottomMargin = bars.bottom + dp(12)
                b.llAskInput.layoutParams = lp
            }
            (b.tvAskHint.layoutParams as FrameLayout.LayoutParams).let { lp ->
                lp.topMargin = bars.top + dp(16)
                b.tvAskHint.layoutParams = lp
            }
            insets
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** 全屏作答期间把悬浮球收起来：它压在全屏截图上既挡视线，也容易被误触。 */
    override fun onResume() {
        super.onResume()
        FloatingBallService.instance?.setBallVisible(false)
    }

    override fun onDestroy() {
        FloatingBallService.instance?.setBallVisible(true)
        super.onDestroy()
    }

    private fun showInputBar() {
        if (b.llAskInput.visibility == View.VISIBLE) return
        b.llAskInput.visibility = View.VISIBLE
        b.tvAskHint.visibility = View.GONE
        b.etAskQuestion.requestFocus()
        runCatching {
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .showSoftInput(b.etAskQuestion, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /** 只留本次要用的那张，缓存里上一次的圈选截图顺手清掉。 */
    private fun cleanupOldShots(keep: String?) {
        runCatching {
            val dir = File(cacheDir, "screen_ask")
            dir.listFiles()?.forEach { f -> if (f.absolutePath != keep) f.delete() }
        }
    }

    private fun send() {
        if (sent) return
        val bmp = source ?: return
        val w = b.askView.width
        val h = b.askView.height
        if (w <= 0 || h <= 0) return

        val sx = bmp.width.toFloat() / w
        val sy = bmp.height.toFloat() / h
        val cropped = runCatching {
            if (currentMode == ScreenAskView.MODE_FULL) {
                // 全屏模式不裁：整屏原样送过去
                bmp
            } else {
                val p = selPath
                if (p != null) cropByPath(bmp, p, sx, sy) else cropByRect(bmp, selRect, sx, sy)
            }
        }.getOrNull()

        if (cropped == null) {
            Toast.makeText(this, "选区太小了，重新圈一下", Toast.LENGTH_SHORT).show()
            return
        }

        val scaled = scaleDown(cropped)
        val dir = File(cacheDir, "screen_ask").apply { mkdirs() }
        val out = File(dir, "ask_${System.currentTimeMillis()}.jpg")
        val ok = runCatching {
            out.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        }.isSuccess
        if (!ok) {
            Toast.makeText(this, "截图保存失败", Toast.LENGTH_SHORT).show()
            return
        }

        sent = true
        val q = b.etAskQuestion.text?.toString()?.trim().orEmpty()
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                action = MainActivity.ACTION_SCREEN_ASK
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_ASK_IMAGE, out.absolutePath)
                putExtra(MainActivity.EXTRA_ASK_QUESTION, q)
            }
        )
        finish()
    }

    private fun cropByRect(src: Bitmap, rect: RectF, sx: Float, sy: Float): Bitmap? {
        val l = (rect.left * sx).toInt().coerceIn(0, src.width - 1)
        val t = (rect.top * sy).toInt().coerceIn(0, src.height - 1)
        val r = (rect.right * sx).toInt().coerceIn(l + 1, src.width)
        val bt = (rect.bottom * sy).toInt().coerceIn(t + 1, src.height)
        if (r - l < 4 || bt - t < 4) return null
        return Bitmap.createBitmap(src, l, t, r - l, bt - t)
    }

    /** 自由圈选：圈内保留原图、圈外填白——白底比透明底更容易被视觉模型当成“要问的东西”。 */
    private fun cropByPath(src: Bitmap, path: Path, sx: Float, sy: Float): Bitmap? {
        val p = Path(path).apply { transform(Matrix().apply { setScale(sx, sy) }) }
        val bounds = RectF()
        p.computeBounds(bounds, true)
        val l = kotlin.math.floor(bounds.left.toDouble()).toInt().coerceIn(0, src.width - 1)
        val t = kotlin.math.floor(bounds.top.toDouble()).toInt().coerceIn(0, src.height - 1)
        val r = kotlin.math.ceil(bounds.right.toDouble()).toInt().coerceIn(l + 2, src.width)
        val bt = kotlin.math.ceil(bounds.bottom.toDouble()).toInt().coerceIn(t + 2, src.height)
        if (r - l < 4 || bt - t < 4) return null

        val out = Bitmap.createBitmap(r - l, bt - t, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        c.save()
        c.translate(-l.toFloat(), -t.toFloat())
        c.clipPath(p)
        c.drawBitmap(src, 0f, 0f, null)
        c.restore()
        return out
    }

    private fun scaleDown(src: Bitmap): Bitmap {
        val maxEdge = maxOf(src.width, src.height)
        if (maxEdge <= MAX_EDGE) return src
        val s = MAX_EDGE.toFloat() / maxEdge
        return Bitmap.createScaledBitmap(
            src,
            (src.width * s).toInt().coerceAtLeast(1),
            (src.height * s).toInt().coerceAtLeast(1),
            true
        )
    }
}