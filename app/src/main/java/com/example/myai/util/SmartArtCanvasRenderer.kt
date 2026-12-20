package com.example.myai.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

object SmartArtCanvasRenderer {

    private val palette = intArrayOf(
        0xFF4472C4.toInt(), 0xFFED7D31.toInt(), 0xFFA5A5A5.toInt(), 0xFFFFC000.toInt(),
        0xFF5B9BD5.toInt(), 0xFF70AD47.toInt()
    )

    fun render(dataBytes: ByteArray, layoutBytes: ByteArray?, width: Int, height: Int, theme: Map<String, Int>): Bitmap {
        val image = Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(image)
        c.drawColor(Color.TRANSPARENT)
        val data = parseOoxmlXml(dataBytes)
        val nodes = data.documentElement.descendants("pt")
            .filter { it.attr("type", "node") !in setOf("parTrans", "sibTrans") }
            .map { it.descendants("t").joinToString(" ") { t -> t.textContent.trim() } }
            .filter { it.isNotBlank() }
        if (nodes.isEmpty()) return image
        val layout = layoutBytes?.let { parseOoxmlXml(it) }
        val unique = layout?.documentElement?.descendants("layoutDef")?.firstOrNull()?.attr("uniqueId").orEmpty()
        val type = when {
            unique.contains("chevron", true) || unique.contains("process", true) -> "process"
            unique.contains("cycle", true) -> "cycle"
            unique.contains("hierarchy", true) || unique.contains("org", true) -> "hierarchy"
            unique.contains("radial", true) || unique.contains("diverging", true) -> "radial"
            unique.contains("pyramid", true) -> "pyramid"
            unique.contains("funnel", true) -> "funnel"
            unique.contains("venn", true) -> "venn"
            unique.contains("matrix", true) -> "matrix"
            unique.contains("relationship", true) || unique.contains("balance", true) -> "relationship"
            else -> "list"
        }
        val box = RectF(12f, 12f, width - 12f, height - 12f)
        when (type) {
            "process" -> process(c, nodes, box, theme)
            "cycle" -> cycle(c, nodes, box, theme)
            "hierarchy" -> hierarchy(c, nodes, box, theme)
            "radial" -> radial(c, nodes, box, theme)
            "pyramid" -> pyramid(c, nodes, box, theme)
            "funnel" -> funnel(c, nodes, box, theme)
            "venn" -> venn(c, nodes, box, theme)
            "matrix" -> matrix(c, nodes, box, theme)
            "relationship" -> relationship(c, nodes, box, theme)
            else -> list(c, nodes, box, theme)
        }
        return image
    }

    private fun color(theme: Map<String, Int>, i: Int): Int = theme["accent${(i % 6) + 1}"] ?: palette[i % palette.size]

    private fun process(c: Canvas, nodes: List<String>, box: RectF, theme: Map<String, Int>) {
        val n = maxOf(nodes.size, 1)
        val item = box.width() / n
        nodes.forEachIndexed { i, text ->
            val x = box.left + item * i
            val p = Path().apply {
                moveTo(x, box.top); lineTo(x + item * 0.85f, box.top); lineTo(x + item, box.centerY()); lineTo(x + item * 0.85f, box.bottom); lineTo(x, box.bottom); lineTo(x + item * 0.15f, box.centerY()); close()
            }
            c.drawPath(p, fillPaint(color(theme, i)))
            textInRect(c, text, RectF(x + item * 0.12f, box.top + 6f, x + item * 0.88f, box.bottom - 6f), Color.WHITE)
        }
    }

    private fun cycle(c: Canvas, nodes: List<String>, box: RectF, theme: Map<String, Int>) {
        val cx = box.centerX(); val cy = box.centerY(); val orbit = minOf(box.width(), box.height()) * 0.34f
        val r = minOf(orbit * 0.32f, 52f)
        c.drawCircle(cx, cy, orbit, linePaint(0xFFB4C7E7.toInt(), 5f))
        nodes.forEachIndexed { i, text ->
            val a = -PI / 2 + i * 2 * PI / nodes.size
            val x = cx + orbit * cos(a); val y = cy + orbit * sin(a)
            c.drawCircle(x.toFloat(), y.toFloat(), r, fillPaint(color(theme, i)))
            textInRect(c, text, RectF(x.toFloat() - r, y.toFloat() - r, x.toFloat() + r, y.toFloat() + r), Color.WHITE)
        }
    }

    private fun hierarchy(c: Canvas, nodes: List<String>, box: RectF, theme: Map<String, Int>) {
        if (nodes.isEmpty()) return
        val root = RectF(box.centerX() - box.width() * 0.18f, box.top, box.centerX() + box.width() * 0.18f, box.top + box.height() * 0.24f)
        c.drawRoundRect(root, 12f, 12f, fillPaint(color(theme, 0)))
        textInRect(c, nodes[0], root, Color.WHITE)
        val children = nodes.drop(1)
        if (children.isEmpty()) return
        val n = children.size
        val cell = box.width() / n
        val y = box.top + box.height() * 0.42f
        val h = box.height() * 0.5f
        val line = linePaint(0xFF7F7F7F.toInt(), 2f)
        c.drawLine(box.centerX(), root.bottom, box.centerX(), y - 12f, line)
        children.forEachIndexed { i, text ->
            val x = box.left + cell * i
            c.drawLine(box.centerX(), y - 12f, x + cell / 2, y - 12f, line)
            c.drawLine(x + cell / 2, y - 12f, x + cell / 2, y, line)
            val rect = RectF(x + 5f, y, x + cell - 5f, y + h)
            c.drawRoundRect(rect, 10f, 10f, fillPaint(color(theme, i + 1)))
            textInRect(c, text, rect, Color.WHITE)
        }
    }

    private fun radial(c: Canvas, nodes: List<String>, box: RectF, theme: Map<String, Int>) {
        if (nodes.isEmpty()) return
        val cx = box.centerX(); val cy = box.centerY(); val orbit = minOf(box.width(), box.height()) * 0.34f
        val core = minOf(box.width(), box.height()) * 0.17f
        c.drawCircle(cx, cy, core, fillPaint(color(theme, 0)))
        textInRect(c, nodes[0], RectF(cx - core, cy - core, cx + core, cy + core), Color.WHITE)
        val spokes = nodes.drop(1)
        spokes.forEachIndexed { i, text ->
            val a = -PI / 2 + i * 2 * PI / spokes.size
            val x = cx + orbit * cos(a); val y = cy + orbit * sin(a)
            c.drawLine((cx + core * cos(a)).toFloat(), (cy + core * sin(a)).toFloat(), x.toFloat(), y.toFloat(), linePaint(color(theme, i + 1), 3f))
            val r = minOf(core * 0.8f, 46f)
            c.drawCircle(x.toFloat(), y.toFloat(), r, fillPaint(color(theme, i + 1)))
            textInRect(c, text, RectF(x.toFloat() - r, y.toFloat() - r, x.toFloat() + r, y.toFloat() + r), Color.WHITE)
        }
    }

    private fun pyramid(c: Canvas, nodes: List<String>, box: RectF, theme: Map<String, Int>) {
        val n = maxOf(nodes.size, 1)
        val h = box.height() / n
        nodes.forEachIndexed { i, text ->
            val top = box.top + h * i
            val topW = box.width() * (i + 1) / n
            val bottomW = box.width() * (i + 2) / n
            val p = Path().apply {
                moveTo(box.centerX() - topW / 2, top); lineTo(box.centerX() + topW / 2, top); lineTo(box.centerX() + bottomW / 2, top + h); lineTo(box.centerX() - bottomW / 2, top + h); close()
            }
            c.drawPath(p, fillPaint(color(theme, i)))
            textInRect(c, text, RectF(box.centerX() - topW / 2, top, box.centerX() + topW / 2, top + h), Color.WHITE)
        }
    }

    private fun funnel(c: Canvas, nodes: List<String>, box: RectF, theme: Map<String, Int>) {
        val n = maxOf(nodes.size, 1)
        val h = box.height() / n
        nodes.forEachIndexed { i, text ->
            val top = box.top + h * i
            val topW = box.width() * (1f - i.toFloat() / n * 0.7f)
            val bottomW = box.width() * (1f - (i + 1f) / n * 0.7f)
            val p = Path().apply {
                moveTo(box.centerX() - topW / 2, top); lineTo(box.centerX() + topW / 2, top); lineTo(box.centerX() + bottomW / 2, top + h); lineTo(box.centerX() - bottomW / 2, top + h); close()
            }
            c.drawPath(p, fillPaint(color(theme, i)))
            textInRect(c, text, RectF(box.centerX() - topW / 2, top, box.centerX() + topW / 2, top + h), Color.WHITE)
        }
    }

    private fun venn(c: Canvas, nodes: List<String>, box: RectF, theme: Map<String, Int>) {
        val r = minOf(box.width(), box.height()) * 0.3f
        val cx = box.centerX(); val cy = box.centerY()
        nodes.take(3).forEachIndexed { i, text ->
            val a = -PI / 2 + i * 2 * PI / maxOf(nodes.take(3).size, 1)
            val x = cx + r * 0.55 * cos(a); val y = cy + r * 0.55 * sin(a)
            c.drawCircle(x.toFloat(), y.toFloat(), r, fillPaint((color(theme, i) and 0x00FFFFFF) or 0xB3000000.toInt()))
            textInRect(c, text, RectF(x.toFloat() - r, y.toFloat() - r, x.toFloat() + r, y.toFloat() + r), Color.WHITE)
        }
    }

    private fun matrix(c: Canvas, nodes: List<String>, box: RectF, theme: Map<String, Int>) {
        val cols = kotlin.math.ceil(kotlin.math.sqrt(nodes.size.toDouble())).toInt().coerceAtLeast(1)
        val rows = kotlin.math.ceil(nodes.size.toDouble() / cols).toInt().coerceAtLeast(1)
        val cw = box.width() / cols; val ch = box.height() / rows
        nodes.forEachIndexed { i, text ->
            val x = box.left + (i % cols) * cw; val y = box.top + (i / cols) * ch
            val rect = RectF(x + 3f, y + 3f, x + cw - 3f, y + ch - 3f)
            c.drawRoundRect(rect, 8f, 8f, fillPaint(color(theme, i)))
            textInRect(c, text, rect, Color.WHITE)
        }
    }

    private fun relationship(c: Canvas, nodes: List<String>, box: RectF, theme: Map<String, Int>) {
        if (nodes.isEmpty()) return
        val cx = box.centerX(); val cy = box.centerY(); val r = minOf(box.width(), box.height()) * 0.22f
        c.drawCircle(cx, cy, r, fillPaint(color(theme, 0)))
        textInRect(c, nodes[0], RectF(cx - r, cy - r, cx + r, cy + r), Color.WHITE)
        nodes.drop(1).forEachIndexed { i, text ->
            val a = -PI / 2 + i * 2 * PI / nodes.drop(1).size
            val x = cx + r * 1.8 * cos(a); val y = cy + r * 1.8 * sin(a)
            c.drawLine(cx, cy, x.toFloat(), y.toFloat(), linePaint(color(theme, i + 1), 3f))
            val nr = r * 0.62f
            c.drawCircle(x.toFloat(), y.toFloat(), nr, fillPaint(color(theme, i + 1)))
            textInRect(c, text, RectF(x.toFloat() - nr, y.toFloat() - nr, x.toFloat() + nr, y.toFloat() + nr), Color.WHITE)
        }
    }

    private fun list(c: Canvas, nodes: List<String>, box: RectF, theme: Map<String, Int>) {
        val h = box.height() / maxOf(nodes.size, 1)
        nodes.forEachIndexed { i, text ->
            val rect = RectF(box.left, box.top + h * i + 3f, box.right, box.top + h * (i + 1) - 3f)
            c.drawRoundRect(rect, 10f, 10f, fillPaint(color(theme, i)))
            textInRect(c, text, RectF(rect.left + 14f, rect.top, rect.right - 14f, rect.bottom), Color.WHITE)
        }
    }

    private fun textInRect(c: Canvas, text: String, rect: RectF, color: Int) {
        if (rect.width() <= 1f || rect.height() <= 1f) return
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 16f; this.color = color; typeface = Typeface.DEFAULT }
        var size = 16f
        var layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, rect.width().toInt().coerceAtLeast(1)).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        var attempts = 0
        while (layout.height > rect.height() && attempts++ < 6) {
            size *= 0.85f; paint.textSize = size
            layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, rect.width().toInt().coerceAtLeast(1)).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        }
        val y = rect.top + (rect.height() - layout.height) / 2f
        c.save(); c.translate(rect.left, y); layout.draw(c); c.restore()
    }

    private fun fillPaint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private fun linePaint(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.STROKE; strokeWidth = width }
}
