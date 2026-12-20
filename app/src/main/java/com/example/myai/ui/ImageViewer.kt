package com.example.myai.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.myai.data.Attachment
import com.example.myai.widget.ZoomableImageView
import java.io.File

/**
 * 全屏图片查看器（图片附件、文档页、工具图片共用）。
 * 用独立全屏 Activity 而不是 Dialog：这台真机上 Dialog 窗口收不到触摸（2026-11-29 实测捏合/按钮全无响应），
 * Activity 窗口是正常路径。支持捏合/双击/按钮缩放、左右翻页、下载（Download/myai/tpsp）。
 */
class ImageViewerActivity : AppCompatActivity() {

    private lateinit var zoom: ZoomableImageView
    private lateinit var pageLabel: TextView
    private lateinit var prevBtn: TextView
    private lateinit var nextBtn: TextView
    private var pages: List<Attachment> = emptyList()
    private var index = 0
    private var title = ""
    /** 单张位图模式（聊天里的 SVG 预览渲染结果），与 images 互斥。 */
    private var oneBitmap: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pages = ImageViewer.pending
        oneBitmap = ImageViewer.pendingBitmap
        index = intent.getIntExtra("index", 0).coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        title = intent.getStringExtra("title").orEmpty()
        if (pages.isEmpty() && oneBitmap == null) { finish(); return }
        if (oneBitmap != null) Log.i("MyAI", "imgview 打开单张位图 ${oneBitmap?.width}x${oneBitmap?.height}")
        else Log.i("MyAI", "imgview 打开 ${pages.size} 张，从第 ${index + 1} 张开始")

        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        zoom = ZoomableImageView(this).apply { setBackgroundColor(Color.BLACK) }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(zoom, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        fun pill(text: String, desc: String, onClick: (() -> Unit)?) = TextView(this).apply {
            this.text = text
            contentDescription = desc
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            minimumWidth = dp(40)
            minimumHeight = dp(40)
            setPadding(dp(8), 0, dp(8), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(0x70000000)
            }
            if (onClick != null) setOnClickListener { onClick() } else isClickable = false
        }

        pageLabel = pill("", "第几页", null)
        val download = pill("↓", "下载") {
            Log.i("MyAI", "imgview 点击下载")
            downloadCurrent()
        }
        // 单张位图（SVG 渲染结果）没有源文件，下载按钮没有意义。
        if (oneBitmap != null) download.visibility = View.GONE
        val close = pill("✕", "关闭") { finish() }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), 0)
            addView(pageLabel, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply { rightMargin = dp(8) })
            addView(download, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(8) })
            addView(close, LinearLayout.LayoutParams(dp(40), dp(40)))
        }
        root.addView(topBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        val zoomIn = pill("＋", "放大") { zoom.zoomBy(1.5f) }
        val zoomOut = pill("－", "缩小") { zoom.zoomBy(1f / 1.5f) }
        val zoomFit = pill("⊡", "适应屏幕") { zoom.resetZoom() }
        val zoomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(zoomIn, LinearLayout.LayoutParams(dp(40), dp(40)).apply { bottomMargin = dp(8) })
            addView(zoomOut, LinearLayout.LayoutParams(dp(40), dp(40)).apply { bottomMargin = dp(8) })
            addView(zoomFit, LinearLayout.LayoutParams(dp(40), dp(40)))
        }
        root.addView(zoomBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(12), dp(24)) })

        prevBtn = pill("‹", "上一页") { step(-1) }
        nextBtn = pill("›", "下一页") { step(1) }
        root.addView(prevBtn, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START or Gravity.CENTER_VERTICAL)
            .apply { setMargins(dp(8), 0, 0, 0) })
        root.addView(nextBtn, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.CENTER_VERTICAL)
            .apply { setMargins(0, 0, dp(8), 0) })

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
        bindPage()
    }

    override fun onDestroy() {
        super.onDestroy()
        zoom.setImageDrawable(null)
        if (isFinishing) {
            ImageViewer.pending = emptyList()
            ImageViewer.pendingBitmap = null
        }
    }

    private fun step(delta: Int) {
        val next = index + delta
        if (next !in pages.indices) return
        index = next
        zoom.setImageDrawable(null)
        bindPage()
    }

    private fun bindPage() {
        val single = oneBitmap
        if (single != null) {
            if (single.isRecycled) {
                Toast.makeText(this, "图片已释放", Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            zoom.setImageBitmapFit(single)
            Log.i("MyAI", "imgview 显示单张位图 ${single.width}x${single.height}")
            pageLabel.visibility = View.GONE
            prevBtn.visibility = View.INVISIBLE
            nextBtn.visibility = View.INVISIBLE
            return
        }
        val att = pages.getOrNull(index) ?: return
        val bmp = decode(att)
        if (bmp == null) {
            Toast.makeText(this, "图片无法读取或已丢失", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        zoom.setImageBitmapFit(bmp)
        Log.i("MyAI", "imgview 显示第 ${index + 1}/${pages.size} 张 ${bmp.width}x${bmp.height}")
        val multi = pages.size > 1
        pageLabel.visibility = if (multi) View.VISIBLE else View.GONE
        pageLabel.text = "${index + 1} / ${pages.size}"
        prevBtn.visibility = if (multi && index > 0) View.VISIBLE else View.INVISIBLE
        nextBtn.visibility = if (multi && index < pages.lastIndex) View.VISIBLE else View.INVISIBLE
    }

    private fun downloadCurrent() {
        val att = pages.getOrNull(index) ?: return
        val bytes = run {
            val f = att.sourcePath?.let { File(it) }
            if (f != null && f.isFile) runCatching { f.readBytes() }.getOrNull()
            else if (!att.base64.isNullOrEmpty()) runCatching {
                android.util.Base64.decode(att.base64, android.util.Base64.DEFAULT)
            }.getOrNull()
            else null
        } ?: run {
            Toast.makeText(this, "文件不存在或已丢失", Toast.LENGTH_SHORT).show()
            return
        }
        val ext = att.mediaType?.substringAfter('/')?.substringBefore('+')?.takeIf { it.length in 2..5 } ?: "jpg"
        val name = com.example.myai.data.DownloadSaver.timestampName("IMG", ext)
        val ok = com.example.myai.data.DownloadSaver.save(this, name, att.mediaType ?: "image/jpeg", bytes)
        Toast.makeText(this, if (ok) "已下载到 Download/myai/tpsp" else "保存失败（存储权限或空间）",
            Toast.LENGTH_SHORT).show()
    }

    /** 解码到 ≤2048，供全屏查看；兼容本地文件与 base64。 */
    private fun decode(att: Attachment): Bitmap? = try {
        val path = att.sourcePath
        when {
            path != null && File(path).isFile -> {
                val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, b)
                val o = BitmapFactory.Options().apply { inSampleSize = sample(b.outWidth, b.outHeight) }
                BitmapFactory.decodeFile(path, o)
            }
            !att.base64.isNullOrEmpty() -> {
                val bytes = android.util.Base64.decode(att.base64, android.util.Base64.DEFAULT)
                val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
                val o = BitmapFactory.Options().apply { inSampleSize = sample(b.outWidth, b.outHeight) }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            }
            else -> null
        }
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    private fun sample(w: Int, h: Int): Int {
        var s = 1
        while (w / s > 2048 || h / s > 2048) s *= 2
        return s
    }
}

/** 全屏查看入口：图片附件、文档页、工具图片统一走 [ImageViewerActivity]。 */
object ImageViewer {

    internal var pending: List<Attachment> = emptyList()

    /** 单张位图入口（聊天里 SVG 预览用），show() 时优先于 pending。 */
    internal var pendingBitmap: Bitmap? = null

    fun show(context: Context, images: List<Attachment>, startIndex: Int = 0, title: String = "") {
        if (images.isEmpty()) return
        pending = images
        pendingBitmap = null
        val intent = Intent(context, ImageViewerActivity::class.java)
            .putExtra("index", startIndex)
            .putExtra("title", title)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** 直接显示一张已在内存里的位图（不落盘、不解码文件）。 */
    fun showBitmap(context: Context, bitmap: Bitmap, title: String = "") {
        pending = emptyList()
        pendingBitmap = bitmap
        val intent = Intent(context, ImageViewerActivity::class.java)
            .putExtra("index", 0)
            .putExtra("title", title)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}