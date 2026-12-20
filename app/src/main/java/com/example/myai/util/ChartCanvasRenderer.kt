package com.example.myai.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import org.w3c.dom.Element
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

object ChartCanvasRenderer {

    private data class Series(val name: String, val values: List<Double>, val color: Int)

    private val palette = intArrayOf(
        0xFF4472C4.toInt(), 0xFFED7D31.toInt(), 0xFFA5A5A5.toInt(), 0xFFFFC000.toInt(),
        0xFF5B9BD5.toInt(), 0xFF70AD47.toInt(), 0xFF264478.toInt(), 0xFF9E480E.toInt()
    )

    fun render(bytes: ByteArray, width: Int, height: Int, theme: Map<String, Int> = emptyMap()): Bitmap {
        val image = Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(image)
        c.drawColor(Color.WHITE)
        val doc = parseOoxmlXml(bytes)
        val chart = doc.documentElement.descendants("chart").firstOrNull() ?: return image
        val plot = chart.child("plotArea") ?: return image
        val type = plot.childElements().firstOrNull { it.localName.endsWith("Chart") }?.localName ?: return image
        val series = plot.children("ser").ifEmpty { plot.descendants("ser") }.mapIndexed { i, s -> readSeries(s, i, theme) }
        if (series.isEmpty()) return image
        val cats = readCategories(plot.children("ser").firstOrNull() ?: plot.descendants("ser").first())
        val legend = series.size > 1
        val top = if (legend) minOf(48f, height * 0.12f) else 18f
        val box = RectF(52f, top, width - 24f, height - 42f)
        when {
            type.contains("barChart") -> drawBar(c, series, cats, box, type.contains("bar3D"), horizontal = plot.child("barDir")?.attr("val") == "bar", stacked = plot.child("grouping")?.attr("val") in setOf("stacked", "percentStacked"))
            type.contains("lineChart") -> drawLine(c, series, cats, box, false)
            type.contains("areaChart") -> drawLine(c, series, cats, box, true)
            type.contains("scatterChart") -> drawScatter(c, series, box)
            type.contains("pieChart") -> drawPie(c, series, cats, box, false)
            type.contains("doughnutChart") -> drawPie(c, series, cats, box, true)
        }
        if (legend) drawLegend(c, series, width, top * 0.55f)
        return image
    }

    private fun readSeries(s: Element, index: Int, theme: Map<String, Int>): Series {
        val name = s.child("tx")?.let { tx ->
            tx.child("v")?.textContent?.trim()
                ?: tx.descendants("strCache").firstOrNull()?.let { cache -> readCache(cache).firstOrNull() }
                ?: tx.descendants("v").firstOrNull()?.textContent?.trim()
        }.orEmpty().ifEmpty { "系列 ${index + 1}" }
        val values = (s.child("val") ?: s.child("yVal"))?.let { v ->
            (v.child("numRef") ?: v.child("numLit"))?.let { ref -> readNumCache(ref.child("numCache") ?: ref.child("numLit")) }
        }.orEmpty()
        val color = s.child("spPr")?.child("solidFill")?.let { fill ->
            fill.child("srgbClr")?.attr("val")?.let { parseHex(it) }
                ?: fill.child("schemeClr")?.attr("val")?.let { theme[it] }
        } ?: palette[index % palette.size]
        return Series(name, values, color)
    }

    private fun readCategories(s: Element?): List<String> {
        if (s == null) return emptyList()
        val cat = s.child("cat") ?: s.child("xVal") ?: return emptyList()
        val str = cat.child("strRef")?.child("strCache")?.let { readCache(it) }
        if (!str.isNullOrEmpty()) return str
        val num = cat.child("numRef")?.child("numCache")?.let { readNumCache(it) }
        return num?.map { formatNumber(it) }.orEmpty()
    }

    private fun readCache(cache: Element): List<String> {
        val count = cache.child("ptCount")?.attr("val")?.toIntOrNull() ?: 0
        val pts = cache.children("pt").sortedBy { it.attrInt("idx") }
        if (pts.isEmpty()) return emptyList()
        val out = ArrayList<String>(maxOf(count, pts.size))
        for (p in pts) {
            val idx = p.attrInt("idx", out.size)
            while (out.size <= idx) out.add("")
            out[idx] = p.child("v")?.textContent?.trim().orEmpty()
        }
        return out
    }

    private fun readNumCache(cache: Element?): List<Double> {
        if (cache == null) return emptyList()
        val count = cache.child("ptCount")?.attr("val")?.toIntOrNull() ?: 0
        val pts = cache.children("pt").sortedBy { it.attrInt("idx") }
        if (pts.isEmpty()) return emptyList()
        val out = ArrayList<Double>(maxOf(count, pts.size))
        for (p in pts) {
            val idx = p.attrInt("idx", out.size)
            while (out.size <= idx) out.add(0.0)
            out[idx] = p.child("v")?.textContent?.trim()?.toDoubleOrNull() ?: 0.0
        }
        return out
    }

    private fun drawBar(c: Canvas, series: List<Series>, cats: List<String>, box: RectF, is3d: Boolean, horizontal: Boolean, stacked: Boolean) {
        val n = maxOf(cats.size, series.maxOfOrNull { it.values.size } ?: 0, 1)
        val values = series.flatMap { it.values }
        val range = axisRange(if (stacked) List(n) { i -> series.sumOf { it.values.getOrElse(i) { 0.0 } } } else values)
        val grid = linePaint(0xFFD9D9D9.toInt(), 0.8f)
        val axis = linePaint(0xFF808080.toInt(), 1f)
        val text = textPaint(11f, 0xFF555555.toInt())
        val steps = 5
        for (i in 0..steps) {
            val v = range.first + (range.second - range.first) * i / steps
            if (horizontal) {
                val x = box.left + box.width() * i / steps
                c.drawLine(x, box.top, x, box.bottom, grid)
                c.drawText(formatNumber(v), x, box.bottom + 16f, text.apply { textAlign = Paint.Align.CENTER })
            } else {
                val y = box.bottom - box.height() * i / steps
                c.drawLine(box.left, y, box.right, y, grid)
                c.drawText(formatNumber(v), box.left - 6f, y + 4f, text.apply { textAlign = Paint.Align.RIGHT })
            }
        }
        if (horizontal) c.drawLine(box.left, box.top, box.left, box.bottom, axis) else c.drawLine(box.left, box.bottom, box.right, box.bottom, axis)
        val group = if (horizontal) box.height() / n else box.width() / n
        for (ci in 0 until n) {
            val label = cats.getOrNull(ci) ?: (ci + 1).toString()
            if (horizontal) c.drawText(label, box.left - 6f, box.top + group * ci + group / 2 + 4f, text.apply { textAlign = Paint.Align.RIGHT })
            else c.drawText(label, box.left + group * ci + group / 2, box.bottom + 32f, text.apply { textAlign = Paint.Align.CENTER })
            var stackBase = 0.0
            for ((si, s) in series.withIndex()) {
                val value = s.values.getOrElse(ci) { 0.0 }
                val denom = if (stacked) maxOf(1.0, series.sumOf { abs(it.values.getOrElse(ci) { 0.0 }) }) else (range.second - range.first)
                val frac = if (stacked) abs(value) / denom else (value - range.first) / denom
                val paint = fillPaint(if (is3d) darken(s.color, si) else s.color)
                if (horizontal) {
                    val y = box.top + group * ci + group * 0.15f
                    val h = group * 0.7f / if (stacked) 1 else series.size
                    val w = (box.width() * frac).toFloat()
                    val yy = if (stacked) y + h * si else y + h * si
                    c.drawRect(box.left, yy, box.left + w, yy + h, paint)
                    if (stacked) stackBase += value
                } else {
                    val x = box.left + group * ci + group * 0.15f
                    val w = group * 0.7f / if (stacked) 1 else series.size
                    val h = (box.height() * frac).toFloat()
                    val base = (if (stacked) box.bottom - box.height() * (stackBase - range.first) / denom else box.bottom - box.height() * (0 - range.first) / denom).toFloat()
                    c.drawRect(x + w * si, base - h, x + w * si + w, base, paint)
                    if (stacked) stackBase += value
                }
            }
        }
    }

    private fun drawLine(c: Canvas, series: List<Series>, cats: List<String>, box: RectF, area: Boolean) {
        val n = maxOf(cats.size, series.maxOfOrNull { it.values.size } ?: 0, 1)
        val range = axisRange(series.flatMap { it.values })
        val grid = linePaint(0xFFD9D9D9.toInt(), 0.8f)
        val text = textPaint(11f, 0xFF555555.toInt())
        for (i in 0..5) {
            val y = box.bottom - box.height() * i / 5
            c.drawLine(box.left, y, box.right, y, grid)
            c.drawText(formatNumber(range.first + (range.second - range.first) * i / 5), box.left - 6f, y + 4f, text.apply { textAlign = Paint.Align.RIGHT })
        }
        for (ci in 0 until n) {
            val label = cats.getOrNull(ci) ?: (ci + 1).toString()
            c.drawText(label, box.left + box.width() * (ci + 0.5f) / n, box.bottom + 30f, text.apply { textAlign = Paint.Align.CENTER })
        }
        for (s in series) {
            val path = android.graphics.Path()
            var fillPath: android.graphics.Path? = null
            if (area) fillPath = android.graphics.Path()
            for (i in 0 until n) {
                val v = s.values.getOrElse(i) { 0.0 }
                val x = box.left + box.width() * (i + 0.5f) / n
                val y = box.bottom - box.height() * (v - range.first) / (range.second - range.first)
                if (i == 0) { path.moveTo(x, y.toFloat()); fillPath?.moveTo(x, box.bottom); fillPath?.lineTo(x, y.toFloat()) }
                else { path.lineTo(x, y.toFloat()); fillPath?.lineTo(x, y.toFloat()) }
            }
            if (area && fillPath != null) {
                fillPath.lineTo(box.right, box.bottom); fillPath.close()
                c.drawPath(fillPath, fillPaint(s.color and 0x66FFFFFF.toInt()))
            }
            c.drawPath(path, linePaint(s.color, 2.2f))
            for (i in 0 until n) {
                val v = s.values.getOrElse(i) { 0.0 }
                val x = box.left + box.width() * (i + 0.5f) / n
                val y = box.bottom - box.height() * (v - range.first) / (range.second - range.first)
                c.drawCircle(x, y.toFloat(), 3f, fillPaint(s.color))
            }
        }
    }

    private fun drawScatter(c: Canvas, series: List<Series>, box: RectF) {
        val xs = series.flatMap { s -> s.values.mapIndexed { i, _ -> i.toDouble() } }
        val ys = series.flatMap { it.values }
        val xr = axisRange(xs); val yr = axisRange(ys)
        for (s in series) {
            val path = android.graphics.Path()
            s.values.forEachIndexed { i, v ->
                val x = box.left + box.width() * (i - xr.first) / (xr.second - xr.first)
                val y = box.bottom - box.height() * (v - yr.first) / (yr.second - yr.first)
                if (i == 0) path.moveTo(x.toFloat(), y.toFloat()) else path.lineTo(x.toFloat(), y.toFloat())
            }
            c.drawPath(path, linePaint(s.color, 2f))
        }
    }

    private fun drawPie(c: Canvas, series: List<Series>, cats: List<String>, box: RectF, doughnut: Boolean) {
        val values = series.first().values
        val total = values.sumOf { abs(it) }.takeIf { it > 0 } ?: 1.0
        val size = minOf(box.width(), box.height()) * 0.8f
        val rect = RectF(box.centerX() - size / 2, box.centerY() - size / 2, box.centerX() + size / 2, box.centerY() + size / 2)
        var angle = -90f
        values.forEachIndexed { i, v ->
            val sweep = (abs(v) / total * 360).toFloat()
            val color = if (series.size == 1) palette[i % palette.size] else series.first().color
            c.drawArc(rect, angle, sweep, true, fillPaint(color))
            angle += sweep
        }
        if (doughnut) {
            val inner = size * 0.28f
            c.drawCircle(rect.centerX(), rect.centerY(), inner, fillPaint(Color.WHITE))
        }
        val text = textPaint(11f, 0xFF555555.toInt())
        angle = -90f
        values.forEachIndexed { i, v ->
            val sweep = (abs(v) / total * 360).toFloat()
            val a = Math.toRadians((angle + sweep / 2).toDouble())
            val r = size * 0.58
            val label = cats.getOrNull(i) ?: (i + 1).toString()
            c.drawText(label, (rect.centerX() + r * cos(a)).toFloat(), (rect.centerY() + r * sin(a)).toFloat() + 4f, text.apply { textAlign = Paint.Align.CENTER })
            angle += sweep
        }
    }

    private fun drawLegend(c: Canvas, series: List<Series>, width: Int, y: Float) {
        val item = width / series.size
        val text = textPaint(11f, 0xFF444444.toInt())
        series.forEachIndexed { i, s ->
            val x = item * i + 8f
            c.drawRect(x, y - 6f, x + 12f, y + 6f, fillPaint(s.color))
            c.drawText(s.name, x + 17f, y + 4f, text)
        }
    }

    private fun axisRange(values: List<Double>): Pair<Double, Double> {
        if (values.isEmpty()) return 0.0 to 100.0
        var min = values.minOrNull() ?: 0.0
        var max = values.maxOrNull() ?: 1.0
        if (abs(max - min) < 1e-9) { max = min + 1.0 }
        if (min > 0 && min < max * 0.25) min = 0.0
        if (max < 0 && max > min * 0.25) max = 0.0
        return min to max
    }

    private fun formatNumber(v: Double): String {
        val a = abs(v)
        return when {
            a >= 1e9 -> "%.1fB".format(v / 1e9)
            a >= 1e6 -> "%.1fM".format(v / 1e6)
            a >= 1e3 -> "%.1fK".format(v / 1e3)
            a >= 10 -> "%.0f".format(v)
            a >= 1 -> "%.1f".format(v).removeSuffix(".0")
            else -> "%.2f".format(v).trimEnd('0').trimEnd('.')
        }
    }

    private fun parseHex(value: String): Int = value.toLongOrNull(16)?.let { (it or 0xFF000000).toInt() } ?: Color.BLACK
    private fun darken(color: Int, factor: Int): Int = Color.rgb(
        (Color.red(color) * (0.82 + factor * 0.03)).toInt().coerceIn(0, 255),
        (Color.green(color) * (0.82 + factor * 0.03)).toInt().coerceIn(0, 255),
        (Color.blue(color) * (0.82 + factor * 0.03)).toInt().coerceIn(0, 255)
    )
    private fun fillPaint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private fun linePaint(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; style = Paint.Style.STROKE; strokeWidth = width
    }
    private fun textPaint(size: Float, color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size; this.color = color
    }
}
