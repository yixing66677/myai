package com.example.myai.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import ru.noties.jlatexmath.JLatexMathDrawable
import kotlin.math.max

/**
 * 把 LaTeX 片段渲染成内联位图（基于原生 jlatexmath）。结果按 (类型|字号|颜色|源码) 缓存，
 * 流式重复刷新时命中缓存不再重排；渲染失败返回 null，调用方按原样回退显示原始 LaTeX。
 */
object MathRenderer {

    // 约 6MB 位图预算；sizeOf 用真实字节数，超出自动淘汰最久未用公式。
    private val cache = object : LruCache<String, Bitmap>(6 shl 20) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * @param sizePx 基准字号（像素）；行内略放大、独立公式明显放大以贴近豆包观感。
     * @param colorInt 字形颜色（与气泡正文同色，浅/深主题自适应）。
     * @param maxWidthPx 可用内容宽度（像素）。公式整图无法换行，超过此宽时按宽等比缩小到放得下，
     *                   避免长公式“凸”出气泡。≤0 表示不限制。
     */
    fun drawable(
        ctx: Context,
        latex: String,
        block: Boolean,
        colorInt: Int,
        sizePx: Float,
        maxWidthPx: Int = 0,
    ): Drawable? {
        if (latex.isBlank()) return null
        val baseKey = "${if (block) 'B' else 'I'}|$sizePx|$colorInt|$latex"
        val bmp = cache.get(baseKey) ?: rasterize(ctx, latex, block, colorInt, sizePx)?.also { cache.put(baseKey, it) } ?: return null
        if (maxWidthPx in 1 until bmp.width) {
            val bucket = max(8, (maxWidthPx / 8) * 8) // 向下分桶：缩放后宽度严格 ≤ 可用宽，杜绝再溢出
            val fitKey = "$baseKey#fit$bucket"
            val fit = cache.get(fitKey) ?: run {
                val nh = max(1, bmp.height.toLong() * bucket / bmp.width)
                runCatching { Bitmap.createScaledBitmap(bmp, bucket, nh.toInt(), true) }.getOrNull()
                    ?.also { cache.put(fitKey, it) } ?: return BitmapDrawable(ctx.resources, bmp)
            }
            return BitmapDrawable(ctx.resources, fit)
        }
        return BitmapDrawable(ctx.resources, bmp)
    }

    /** 真实排印到原始位图（不含缩放）。先按原样排，失败则去掉 \boxed/\fbox 等包裹再排一次（降级）。 */
    private fun rasterize(ctx: Context, latex: String, block: Boolean, colorInt: Int, sizePx: Float): Bitmap? =
        buildBitmap(latex, block, colorInt, sizePx)
            ?: run { val s = unwrapBoxes(latex); if (s != latex) buildBitmap(s, block, colorInt, sizePx) else null }

    private fun buildBitmap(latex: String, block: Boolean, colorInt: Int, sizePx: Float): Bitmap? = try {
        val d = JLatexMathDrawable.builder(latex)
            .textSize(sizePx * (if (block) 1.35f else 1.1f))
            .color(colorInt)
            .align(if (block) JLatexMathDrawable.ALIGN_CENTER else JLatexMathDrawable.ALIGN_LEFT)
            .build()
        val w = max(1, d.intrinsicWidth)
        val h = max(1, d.intrinsicHeight)
        if (w > 8000 || h > 8000) null // 超限纹理退回文本
        else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
            val canvas = Canvas(b)
            d.setBounds(0, 0, w, h)
            d.draw(canvas)
        }
    } catch (e: Throwable) {
        null // 解析/绘制异常都按“无法排版”处理
    }

    /** 去掉 \boxed{…} / \fbox{…} 包裹（保留内容），用于 jlatexmath 不支持这些命令时的降级。 */
    private fun unwrapBoxes(s: String): String {
        var out = s
        for (cmd in arrayOf("boxed", "fbox")) out = unwrapOnce(out, cmd)
        return out
    }

    private fun unwrapOnce(s: String, cmd: String): String {
        val tag = "\\" + cmd
        if (!s.contains(tag)) return s
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            if (s.startsWith(tag, i) && i + tag.length < s.length && s[i + tag.length] == '{') {
                val open = i + tag.length
                val close = matchBrace(s, open)
                if (close > 0) { sb.append(unwrapOnce(s.substring(open + 1, close), cmd)); i = close + 1; continue }
            }
            sb.append(s[i]); i++
        }
        return sb.toString()
    }

    private fun matchBrace(s: String, open: Int): Int {
        var depth = 0
        var i = open
        while (i < s.length) {
            if (s[i] == '{') depth++
            else if (s[i] == '}') { depth--; if (depth == 0) return i }
            i++
        }
        return -1
    }

    fun clearCache() = cache.evictAll()
}
