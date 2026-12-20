package com.example.myai.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.LeadingMarginSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import com.caverock.androidsvg.SVG
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Collections
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

object DocCanvasRenderer {

    data class Result(
        val pages: Map<Int, ByteArray>,
        val unsupported: Map<Int, String>,
        val notes: List<String>
    )

    private const val PAGE_W = 595f
    private const val PAGE_H = 842f
    private const val PAD = 48f
    private const val TWIP_TO_PT = 0.05f

    /**
     * 自研图元转 SVG（矢量形状、EMF/WMF）统一按 96dpi 写 width/height，也就是「像素」；
     * 排版用的是磅。1px = 0.75pt，不换算就等于把每个图形都放大 4/3，再叠加「放大到填满」
     * 的算法，一个 170×200 磅的圆柱能被吹成占满整行、还连带把后面内容挤到好几页去。
     */
    private const val PX_TO_PT = 0.75f

    /** 超采样倍数：图元按矢量渲染，多铺几倍像素换清晰度（位图不放大，最多原分辨率）。 */
    private const val SS = 2.5f

    private sealed class Unit
    private class ParaUnit(val p: DocBinary.Para) : Unit()
    private class Cell(val paras: List<DocBinary.Para>)
    private class RowUnit(val cells: List<Cell>, val centers: IntArray)
    private class TableUnit(val rows: List<RowUnit>) : Unit()

    private sealed class Block
    private data class ParagraphBlock(
        val layout: StaticLayout,
        val width: Float,
        val before: Float,
        val after: Float,
        val bullet: String?,
        val bulletIndent: Float,
        val bulletSize: Float,
        val pageBreakBefore: Boolean = false
    ) : Block() {
        val height: Float get() = before + layout.height + after
    }

    private data class RowBlock(
        val widths: List<Float>,
        val cells: List<List<ParagraphBlock>>,
        val height: Float
    ) : Block()

    private class IndentSpan(private val first: Int, private val rest: Int) : LeadingMarginSpan {
        override fun getLeadingMargin(firstLine: Boolean): Int = if (firstLine) first else rest
        override fun drawLeadingMargin(
            canvas: Canvas?, paint: Paint?, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int,
            text: CharSequence?, start: Int, end: Int, first: Boolean, layout: Layout?
        ) = Unit
    }

    fun render(
        doc: DocBinary,
        maxPages: Int,
        longEdge: Int = 1802,
        leadingText: String? = null
    ): Result = renderParagraphs(doc.paragraphs, maxPages, longEdge, leadingText)

    internal fun renderParagraphs(
        source: List<DocBinary.Para>,
        maxPages: Int,
        longEdge: Int = 1802,
        leadingText: String? = null,
        pageWidth: Float = PAGE_W,
        pageHeight: Float = PAGE_H,
        padLeft: Float = PAD,
        padRight: Float = PAD,
        padTop: Float = PAD,
        padBottom: Float = PAD
    ): Result {
        val limit = maxPages.coerceAtLeast(1)
        val contentW = (pageWidth - padLeft - padRight).coerceAtLeast(1f)
        val contentH = (pageHeight - padTop - padBottom).coerceAtLeast(1f)
        val bitmaps = ArrayList<Bitmap>()
        val directScaleCache = HashMap<Bitmap, Bitmap>()
        val notes = ArrayList<String>()
        val paras = ArrayList(source)
        if (!leadingText.isNullOrBlank()) {
            val lead = leadingText.lineSequence().take(40).mapIndexed { i, line ->
                DocBinary.Para(
                    listOf(DocBinary.Span(line, bold = i == 0)),
                    0, 0, 0, 0, if (i == 0) 60 else 0, 0, false, false
                )
            }.toList()
            paras.addAll(0, lead)
        }

        val blocks = try {
            buildBlocks(units(paras), bitmaps, notes, contentW, contentH, directScaleCache)
        } catch (ex: Exception) {
            bitmaps.forEach { runCatching { it.recycle() } }
            return Result(emptyMap(), mapOf(0 to (ex.message ?: ex.javaClass.simpleName)), notes)
        }
        if (blocks.isEmpty()) return Result(emptyMap(), emptyMap(), listOf("正文是空的"))

        val k = longEdge / maxOf(pageWidth, pageHeight)
        val out = LinkedHashMap<Int, ByteArray>()
        var pageOpen = false
        var pageIndex = 0
        var bmp: Bitmap? = null
        var canvas: Canvas? = null
        var y = padTop
        var truncated = false

        fun startPage() {
            if (pageOpen || out.size >= limit) return
            val image = Bitmap.createBitmap(
                (pageWidth * k).toInt().coerceAtLeast(1),
                (pageHeight * k).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            val c = Canvas(image)
            c.scale(k.toFloat(), k.toFloat())
            c.drawColor(Color.WHITE)
            bmp = image
            canvas = c
            y = padTop
            pageOpen = true
        }

        fun finishPage() {
            if (!pageOpen) return
            val image = bmp ?: return
            val jpg = ByteArrayOutputStream()
            image.compress(Bitmap.CompressFormat.JPEG, 92, jpg)
            out[pageIndex] = jpg.toByteArray()
            image.recycle()
            bmp = null
            canvas = null
            pageOpen = false
            pageIndex++
        }

        fun nextPage() {
            finishPage()
            if (out.size < limit) startPage()
        }

        fun drawBullet(c: Canvas, block: ParagraphBlock, x: Float, baseline: Float) {
            val bullet = block.bullet ?: return
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                isSubpixelText = true
                typeface = Typeface.DEFAULT
                textSize = block.bulletSize.coerceAtLeast(1f)
                color = Color.BLACK
            }
            c.drawText(bullet, x + block.bulletIndent, baseline, paint)
        }

        fun drawParagraphFully(c: Canvas, block: ParagraphBlock, x: Float, top: Float): Float {
            var cy = top + block.before
            c.save()
            c.translate(x, cy)
            block.layout.draw(c)
            c.restore()
            if (block.bullet != null) {
                drawBullet(c, block, x, cy + block.layout.getLineBaseline(0))
            }
            cy += block.layout.height + block.after
            return cy
        }

        fun drawParagraph(block: ParagraphBlock): Boolean {
            if (out.size >= limit) { truncated = true; return false }
            startPage()
            var line = 0
            while (line < block.layout.lineCount) {
                if (out.size >= limit) { truncated = true; return false }
                if (!pageOpen || y >= pageHeight - padBottom - 0.5f) nextPage()
                val c = canvas ?: return false
                val remaining = (pageHeight - padBottom - y).toFloat()
                val lineTop = block.layout.getLineTop(line)
                val firstBottom = block.layout.getLineTop(line + 1)
                if (firstBottom - lineTop > remaining && y > padTop + 0.5f) {
                    nextPage()
                    continue
                }
                if (firstBottom - lineTop > contentH) {
                    throw IllegalStateException("单行文字超过一页高")
                }
                var end = line + 1
                while (end < block.layout.lineCount &&
                    block.layout.getLineTop(end + 1) - lineTop <= remaining
                ) end++
                val h = (block.layout.getLineTop(end) - lineTop).toFloat()
                val before = if (line == 0) block.before else 0f
                if (before > 0f && y + before + h > pageHeight - padBottom && y > padTop + 0.5f) {
                    nextPage()
                    continue
                }
                y += before
                c.save()
                c.clipRect(padLeft, y, padLeft + block.width, y + h)
                c.translate(padLeft, y - lineTop)
                block.layout.draw(c)
                c.restore()
                if (line == 0 && block.bullet != null) {
                    drawBullet(c, block, padLeft, y + block.layout.getLineBaseline(0) - lineTop)
                }
                y += h
                line = end
                if (line < block.layout.lineCount) nextPage()
            }
            y += block.after
            return true
        }

        fun drawRow(c: Canvas, row: RowBlock, top: Float) {
            val left = padLeft
            val right = padLeft + row.widths.sum()
            val bottom = top + row.height
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            c.drawRect(left, top, right, bottom, fill)
            val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(127, 127, 127)
                style = Paint.Style.STROKE
                strokeWidth = 0.75f
            }
            c.drawRect(left, top, right, bottom, grid)
            var x = left
            for (i in row.widths.indices) {
                val w = row.widths[i]
                if (i > 0) c.drawLine(x, top, x, bottom, grid)
                var cy = top + 4f
                for (p in row.cells.getOrElse(i) { emptyList() }) {
                    cy = drawParagraphFully(c, p, x + 6f, cy)
                }
                x += w
            }
        }

        try {
            for (block in blocks) {
                if (out.size >= limit) { truncated = true; break }
                when (block) {
                    is ParagraphBlock -> {
                        if (block.pageBreakBefore && pageOpen && y > padTop + 0.5f) nextPage()
                        if (!drawParagraph(block)) break
                    }
                    is RowBlock -> {
                        if (!pageOpen || y + block.height > pageHeight - padBottom) nextPage()
                        val c = canvas ?: break
                        if (block.height > contentH) {
                            c.save()
                            c.translate(padLeft, y)
                            c.scale(1f, contentH / block.height)
                            drawRow(c, block, 0f)
                            c.restore()
                            y += contentH
                        } else {
                            drawRow(c, block, y)
                            y += block.height
                        }
                    }
                }
            }
        } catch (ex: Exception) {
            bmp?.recycle()
            bmp = null
            canvas = null
            bitmaps.forEach { runCatching { it.recycle() } }
            return Result(emptyMap(), mapOf(pageIndex to (ex.message ?: ex.javaClass.simpleName)), notes)
        }
        finishPage()
        bitmaps.forEach { runCatching { it.recycle() } }
        if (truncated) notes.add("达到页数上限，后面的内容没有排成图片")
        return Result(Collections.unmodifiableMap(out), emptyMap(), notes)
    }

    private fun buildBlocks(units: List<Unit>, bitmaps: MutableList<Bitmap>, notes: MutableList<String>, contentW: Float, contentH: Float, directScaleCache: MutableMap<Bitmap, Bitmap>): List<Block> {
        val out = ArrayList<Block>()
        for (unit in units) {
            when (unit) {
                is ParaUnit -> out.add(buildParagraph(unit.p, contentW, bitmaps, notes, contentH, directScaleCache))
                is TableUnit -> for (row in unit.rows) out.add(buildRow(row, bitmaps, notes, contentW, contentH, directScaleCache))
                else -> Unit
            }
        }
        return out
    }

    private fun buildRow(row: RowUnit, bitmaps: MutableList<Bitmap>, notes: MutableList<String>, contentW: Float, contentH: Float, directScaleCache: MutableMap<Bitmap, Bitmap>): RowBlock {
        val cols = maxOf(row.cells.size, 1)
        val widths = ArrayList<Float>(cols)
        if (row.centers.size >= cols + 1) {
            for (i in 0 until cols) {
                val w = (row.centers[i + 1] - row.centers[i]) * TWIP_TO_PT
                widths.add(w.coerceIn(24f, contentW))
            }
        } else {
            repeat(cols) { widths.add((contentW / cols).toFloat()) }
        }
        val sum = widths.sum()
        if (sum > contentW) {
            val scale = contentW / sum
            for (i in widths.indices) widths[i] = (widths[i] * scale).toFloat()
        }
        val cells = ArrayList<List<ParagraphBlock>>(cols)
        var maxHeight = 20f
        for (i in 0 until cols) {
            val cell = row.cells.getOrNull(i)
            val list = ArrayList<ParagraphBlock>()
            var h = 0f
            if (cell != null) {
                for (p in cell.paras) {
                    val block = buildParagraph(p, (widths[i] - 12f).coerceAtLeast(20f), bitmaps, notes, contentH, directScaleCache)
                    list.add(block)
                    h += block.height
                }
            }
            cells.add(list)
            maxHeight = max(maxHeight, h + 8f)
        }
        return RowBlock(widths, cells, maxHeight)
    }

    private fun buildParagraph(
        p: DocBinary.Para,
        width: Float,
        bitmaps: MutableList<Bitmap>,
        notes: MutableList<String>,
        contentH: Float,
        directScaleCache: MutableMap<Bitmap, Bitmap>
    ): ParagraphBlock {
        val left = p.indLeft * TWIP_TO_PT + maxOf(p.level - 1, 0) * 16.5
        val first = p.indFirst * TWIP_TO_PT
        val bullet = if (p.level > 0) "•" else null
        val bulletGap = if (bullet != null) 12.0 else 0.0
        val restIndent = left + bulletGap
        val firstIndent = if (bullet != null) restIndent + first else left + first
        val ss = SpannableStringBuilder()
        var maxSize = 10.5
        for (span in p.spans) {
            val image = span.image
            if (image != null) {
                val direct = span.imageBitmap != null
                val bmp = if (direct) {
                    val src = span.imageBitmap!!
                    directScaleCache[src] ?: run {
                        val targetW = (span.imageWidth ?: width).coerceIn(1f, width)
                        val targetH = (span.imageMaxHeight ?: contentH.toDouble()).toFloat().coerceAtLeast(1f)
                        val s = minOf(targetW / src.width, targetH / src.height)
                        val scaled = if (s < 1f) {
                            Bitmap.createScaledBitmap(src, (src.width * s).toInt().coerceAtLeast(1), (src.height * s).toInt().coerceAtLeast(1), true)
                        } else src
                        bitmaps.add(src)
                        if (scaled !== src) bitmaps.add(scaled)
                        drawWidthPt(scaled, scaled.width.toFloat())
                        directScaleCache[src] = scaled
                        scaled
                    }
                } else {
                    // 文档里给了图片大小（doc 的 FSPA / 图元自身尺寸）就按它排版，
                    // 只在超过正文宽时收到正文宽——一律撑满宽会把一页的图文挤成好几页。
                    val wMax = (span.imageWidth ?: width).coerceIn(1f, width)
                    val hMax = (span.imageMaxHeight ?: contentH.toDouble()).toFloat().coerceIn(1f, contentH)
                    decodeImage(image, wMax.toInt(), hMax.toInt(), bitmaps)
                }
                val start = ss.length
                ss.append("\uFFFC")
                ss.setSpan(ImageSpan(bmp, ImageSpan.ALIGN_BOTTOM), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                continue
            }
            if (span.text.isEmpty()) continue
            val text = DocBinary.normalizeSymbolText(span.fontName, span.text)
            if (text.isEmpty()) continue
            val start = ss.length
            ss.append(text)
            val size = span.size.coerceAtLeast(1.0)
            maxSize = max(maxSize, size)
            ss.setSpan(AbsoluteSizeSpan(size.toInt(), true), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (span.bold || span.italic) {
                val style = (if (span.bold) Typeface.BOLD else 0) or (if (span.italic) Typeface.ITALIC else 0)
                ss.setSpan(StyleSpan(style), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            span.color?.let {
                ss.setSpan(ForegroundColorSpan(it or 0xFF000000.toInt()), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            span.fontName?.takeIf { it.isNotBlank() && !DocBinary.isSymbolFont(it) }?.let {
                ss.setSpan(TypefaceSpan(it), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        if (ss.isEmpty()) ss.append(" ")
        ss.setSpan(
            IndentSpan(ceil(firstIndent).toInt(), ceil(restIndent).toInt()),
            0, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        val align = when (p.jc) {
            1 -> Layout.Alignment.ALIGN_CENTER
            2 -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }
        val layout = StaticLayout.Builder.obtain(ss, 0, ss.length, textPaint(), floor(width).toInt().coerceAtLeast(1))
            .setAlignment(align)
            .setLineSpacing(0f, 1.25f)
            .build()
        return ParagraphBlock(
            layout,
            width,
            (p.before * TWIP_TO_PT).toFloat(),
            (p.after * TWIP_TO_PT).toFloat(),
            bullet,
            left.toFloat(),
            (maxSize * 0.55).toFloat(),
            p.pageBreakBefore
        )
    }

    private fun textPaint() = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        isSubpixelText = true
        typeface = Typeface.DEFAULT
        color = Color.BLACK
    }

    internal fun decodeImage(uri: String, maxWidth: Int, maxHeight: Int, bitmaps: MutableList<Bitmap>): Bitmap {
        val comma = uri.indexOf(',')
        val bytes = if (comma >= 0) Base64.getDecoder().decode(uri.substring(comma + 1)) else return error("图片数据缺少 base64")
        val svg = uri.startsWith("data:image/svg+xml", true)
        val wmf = uri.startsWith("data:image/wmf", true)
        val emf = uri.startsWith("data:image/emf", true)
        if (wmf || emf) return decodeVector(bytes, wmf, maxWidth, maxHeight).also { bitmaps.add(it) }
        if (svg) {
            val xml = String(bytes, Charsets.UTF_8)
            val image = runCatching {
                val clean = sanitizeSvg(xml)
                val probe = SVG.getFromString(clean)
                val box = probe.documentViewBox
                val iw = if (probe.documentWidth > 0f) probe.documentWidth else box?.width() ?: 340f
                val ih = if (probe.documentHeight > 0f) probe.documentHeight else box?.height() ?: 255f
                // 自然尺寸换成磅；只缩不放（超过 1 的缩放比会把小图形吹大、行高虚占）。
                val natW = (iw * PX_TO_PT).coerceAtLeast(1f)
                val natH = (ih * PX_TO_PT).coerceAtLeast(1f)
                val scale = minOf(maxWidth / natW, maxHeight / natH, 1f)
                val wPt = (natW * scale).coerceAtLeast(1f)
                val hPt = (natH * scale).coerceAtLeast(1f)
                val ss = minOf(SS, 1600f / maxOf(wPt, hPt))
                val bw = (wPt * ss).toInt().coerceAtLeast(1)
                val bh = (hPt * ss).toInt().coerceAtLeast(1)
                // 同上：根宽高不改成位图像素的话，AndroidSVG 按文档像素 1:1 画，
                // 圆柱/剪角矩形只占到位图一角，外面预留的却是整行尺寸——「图小、空档大」。
                val parsed = SVG.getFromString(svgRootPx(clean, bw, bh))
                Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also {
                    parsed.renderToCanvas(Canvas(it), RectF(0f, 0f, bw.toFloat(), bh.toFloat()))
                    drawWidthPt(it, wPt)
                }
            }.getOrElse { renderSimpleSvg(bytes, maxWidth, maxHeight) }
            bitmaps.add(image)
            return image
        }
        // inScaled=false：不让系统按文件里的 DPI 预先放大位图（一张 96dpi 的照片在 560dpi 屏上
        // 会被解成 5.8 倍、上百 MB），再由 drawWidthPt 把显示尺寸钉回排版用的 pt。
        val opts = BitmapFactory.Options().apply { inScaled = false }
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: error("图片解码失败")
        // 位图的「原始大小」= 像素按 96dpi 折成磅；只缩不放，缩小到显示尺寸的 2 倍像素为止。
        val natW = (src.width * PX_TO_PT).coerceAtLeast(1f)
        val natH = (src.height * PX_TO_PT).coerceAtLeast(1f)
        val scale = minOf(maxWidth / natW, maxHeight / natH, 1f)
        val wPt = (natW * scale).coerceAtLeast(1f)
        val targetW = minOf(src.width, (wPt * 2f).toInt().coerceAtLeast(1))
        val image = if (targetW < src.width) {
            Bitmap.createScaledBitmap(src, targetW, (src.height.toLong() * targetW / src.width).toInt().coerceAtLeast(1), true)
                .also { src.recycle() }
        } else src
        drawWidthPt(image, wPt)
        bitmaps.add(image)
        return image
    }

    /**
     * ImageSpan 排版用的是 Drawable 的 intrinsic 尺寸 = 像素 × 160 ÷ 位图密度。
     * 位图自带文件/屏幕 DPI（本机 560）时会被打回 0.29 倍，整页图就全挤成小图；
     * 这里把密度钉成「按 [widthPt] 磅显示」，超采样出来的细节同时保住。
     */
    internal fun drawWidthPt(bmp: Bitmap, widthPt: Float): Bitmap {
        bmp.density =
            if (widthPt <= 0f) Bitmap.DENSITY_NONE else (160f * bmp.width / widthPt).toInt().coerceAtLeast(1)
        return bmp
    }

    /** 调试用：每次矢量图光栅化的实际缩放参数，只由 debug 源码集的 DebugRenderActivity 取用。 */
    internal val vectorDebugLog = ArrayList<String>()

    private fun decodeVector(bytes: ByteArray, wmf: Boolean, maxWidth: Int, maxHeight: Int): Bitmap {
        data class VecText(val x: Double, val y: Double, val size: Double, val color: Int, val text: String, val baseline: Boolean)
        data class VecOut(val svg: String, val texts: List<VecText>, val box: DoubleArray?)
        val out: VecOut = if (wmf) {
            val w = WmfSvg.svg(bytes) ?: error("WMF 解析失败")
            VecOut(w.svg, w.texts.map { VecText(it.x, it.y, it.size, it.color, it.text, false) }, w.box)
        } else {
            // EMF 的文字直接写进 SVG，和图形同一次渲染：以前图形交给 AndroidSVG、文字另外 drawText，
            // 两边尺度不一致（图形被画小、数字散在周围），一张图表就成了「柱子一小团、刻度散一片」。
            val e = EmfSvg.svg(bytes) ?: error("EMF 解析失败")
            VecOut(e.svg, e.texts.map { VecText(it.x, it.y, it.size, it.color, it.text, true) }, null)
        }
        val clean = SvgSanitizer.sanitize(out.svg)
        val vb = out.box ?: Regex("viewBox=\"([-0-9.]+) ([-0-9.]+) ([-0-9.]+) ([-0-9.]+)\"")
            .find(clean)?.groupValues?.drop(1)?.map { it.toDouble() }?.toDoubleArray()
        val box = vb ?: doubleArrayOf(0.0, 0.0, 640.0, 480.0)
        val uw = box[2].coerceAtLeast(1.0)
        val uh = box[3].coerceAtLeast(1.0)
        // want=图元单位→pt 的缩放（决定占多宽），raster=图元单位→位图像素（决定清晰度，最多 1600）。
        // 元文件的设备单位是 96dpi 像素，换成磅要乘 0.75；缩放比一律不许大于 1，
        // 否则一张图表预览会被放大填满，行高、页数全都跟着变。
        val natW = (uw * PX_TO_PT).coerceAtLeast(1.0)
        val natH = (uh * PX_TO_PT).coerceAtLeast(1.0)
        val want = minOf(maxWidth / natW, maxHeight / natH, 1.0).coerceAtLeast(0.01)
        val wPt = (natW * want).coerceAtLeast(1.0)
        val hPt = (natH * want).coerceAtLeast(1.0)
        val ss = minOf(SS.toDouble(), 1600.0 / maxOf(wPt, hPt))
        val raster = (wPt * ss / uw).coerceAtLeast(0.01)
        val bw = (uw * raster).toInt().coerceAtLeast(1)
        val bh = (uh * raster).toInt().coerceAtLeast(1)
        // AndroidSVG 的 renderToCanvas(canvas, RectF) 只把给的矩形当作「百分号单位」的参照，
        // 真正落笔仍按文档自身的 width/height 像素 1:1：494×296 的图表画进 926×556 的位图只占 53%，
        // 于是图表和矢量形状全体偏小（文字手工补画时反而是正常大小，两边就对不上）。
        // 把根元素的宽高改成位图像素，它才会铺满整张位图。
        val svg = SVG.getFromString(svgRootPx(clean, bw, bh))
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        svg.renderToCanvas(c, RectF(0f, 0f, bw.toFloat(), bh.toFloat()))
        if (vectorDebugLog.size < 40) vectorDebugLog.add(
            "vec wmf=$wmf box=${box.joinToString(",")} nat=${"%.1f".format(natW)}x${"%.1f".format(natH)} " +
                "max=$maxWidth x $maxHeight want=$want wPt=${"%.1f".format(wPt)} ss=${"%.2f".format(ss)} " +
                "raster=${"%.4f".format(raster)} bmp=$bw x $bh texts=${out.texts.size}"
        )
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT }
        // 只有 WMF 还需要手工补字（它的颜色是调色板序号，得单独换算）；EMF 的字已在 SVG 里。
        for (t in if (wmf) out.texts else emptyList()) {
            paint.textSize = (t.size * raster * 0.9).toFloat().coerceAtLeast(1f)
            paint.color = if (wmf) colorRefArgb(t.color) else t.color or 0xFF000000.toInt()
            val baseline = if (t.baseline) 0f else -paint.fontMetricsInt.ascent.toFloat()
            c.drawText(t.text, ((t.x - box[0]) * raster).toFloat(), ((t.y - box[1]) * raster).toFloat() + baseline, paint)
        }
        return drawWidthPt(bmp, wPt.toFloat())
    }

    private fun colorRefArgb(color: Int): Int {
        val r = color and 0xFF
        val g = (color ushr 8) and 0xFF
        val b = (color ushr 16) and 0xFF
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun sanitizeSvg(xml: String): String = SvgSanitizer.sanitize(xml)

    /**
     * 把根 `<svg>` 的 width/height 改成位图像素（没有就补上）。
     * AndroidSVG 落笔按文档自身的像素尺寸 1:1，只把传入矩形当百分号参照——
     * 不给对尺寸，图就只占位图一角（实测差 0.53 倍，正好是 96dpi 像素→磅再超采样后的比例）。
     */
    private fun svgRootPx(xml: String, wPx: Int, hPx: Int): String {
        val m = Regex("<svg\\b[^>]*>").find(xml) ?: return xml
        var tag = m.value
        for ((n, v) in listOf("width" to wPx.toString(), "height" to hPx.toString())) {
            val re = Regex("\\b$n\\s*=\\s*\"[^\"]*\"")
            tag = if (re.containsMatchIn(tag)) re.replaceFirst(tag, "$n=\"$v\"")
            else tag.replaceFirst("<svg", "<svg $n=\"$v\"")
        }
        return StringBuilder(xml).replaceRange(m.range.first, m.range.last + 1, tag).toString()
    }

    private fun renderSimpleSvg(bytes: ByteArray, maxWidth: Int, maxHeight: Int): Bitmap {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
        val root = doc.documentElement
        val vb = root.getAttribute("viewBox").trim().split(Regex("\\s+"))
            .mapNotNull { it.toDoubleOrNull() }
        var minX = vb.getOrNull(0) ?: 0.0
        var minY = vb.getOrNull(1) ?: 0.0
        var width = vb.getOrNull(2) ?: 0.0
        var height = vb.getOrNull(3) ?: 0.0
        if (width <= 0.0 || height <= 0.0) {
            minX = 0.0; minY = 0.0; width = 340.0; height = 120.0
        }
        val natW = (width * PX_TO_PT).coerceAtLeast(1.0)
        val natH = (height * PX_TO_PT).coerceAtLeast(1.0)
        val scale = minOf(maxWidth / natW, maxHeight / natH, 1.0)
        val wPt = (natW * scale).coerceAtLeast(1.0)
        val hPt = (natH * scale).coerceAtLeast(1.0)
        val image = Bitmap.createBitmap(
            (wPt * 2).toInt().coerceAtLeast(1),
            (hPt * 2).toInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888
        )
        drawWidthPt(image, wPt.toFloat())
        val c = Canvas(image)
        c.scale(image.width / width.toFloat(), image.height / height.toFloat())
        c.translate((-minX).toFloat(), (-minY).toFloat())
        c.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun walk(e: Element) {
            when (e.localName) {
                "rect" -> {
                    val x = e.getAttribute("x").toFloatOrNull() ?: 0f
                    val y = e.getAttribute("y").toFloatOrNull() ?: 0f
                    val w = e.getAttribute("width").toFloatOrNull() ?: 0f
                    val h = e.getAttribute("height").toFloatOrNull() ?: 0f
                    paint.color = svgColor(e.getAttribute("fill"), Color.WHITE)
                    c.drawRect(x, y, x + w, y + h, paint)
                }
                "line" -> {
                    paint.color = svgColor(e.getAttribute("stroke"), Color.BLACK)
                    paint.strokeWidth = e.getAttribute("stroke-width").toFloatOrNull() ?: 1f
                    c.drawLine(
                        e.getAttribute("x1").toFloatOrNull() ?: 0f,
                        e.getAttribute("y1").toFloatOrNull() ?: 0f,
                        e.getAttribute("x2").toFloatOrNull() ?: 0f,
                        e.getAttribute("y2").toFloatOrNull() ?: 0f,
                        paint
                    )
                }
                "text" -> {
                    paint.color = svgColor(e.getAttribute("fill"), Color.BLACK)
                    paint.strokeWidth = 0f
                    paint.textSize = e.getAttribute("font-size").toFloatOrNull() ?: 12f
                    c.drawText(
                        e.textContent,
                        e.getAttribute("x").toFloatOrNull() ?: 0f,
                        e.getAttribute("y").toFloatOrNull() ?: 0f,
                        paint
                    )
                }
            }
            for (i in 0 until e.childNodes.length) {
                val n = e.childNodes.item(i)
                if (n is Element) walk(n)
            }
        }
        walk(root)
        return image
    }

    private fun svgColor(value: String, fallback: Int): Int {
        if (value.startsWith("#")) {
            val hex = value.removePrefix("#")
            val n = hex.toLongOrNull(16) ?: return fallback
            return when (hex.length) {
                6 -> (n or 0xFF000000).toInt()
                8 -> (n shl 8).toInt()
                else -> fallback
            }
        }
        return when (value.lowercase()) {
            "black" -> Color.BLACK
            "white" -> Color.WHITE
            "red" -> Color.RED
            "blue" -> Color.BLUE
            "green" -> Color.GREEN
            else -> fallback
        }
    }

    private fun units(paras: List<DocBinary.Para>): List<Unit> {
        val out = ArrayList<Unit>(paras.size)
        val rows = ArrayList<RowUnit>()
        var cells = ArrayList<Cell>()
        var buf = ArrayList<DocBinary.Para>()
        var centers = IntArray(0)
        var inTable = false

        fun flushRow() {
            if (cells.isNotEmpty()) { rows.add(RowUnit(ArrayList(cells), centers)); cells.clear() }
        }
        fun flushTable() {
            flushRow()
            if (rows.isNotEmpty()) { out.add(TableUnit(ArrayList(rows))); rows.clear() }
            inTable = false
        }

        for (p in paras) {
            if (p.tcCenters.size > 1) centers = p.tcCenters
            when {
                p.cellEnd -> {
                    inTable = true
                    val emptyMarker = p.spans.none { !it.text.isBlank() || it.image != null }
                    if (emptyMarker && cells.isNotEmpty() && !p.isRowEnd) {
                        flushRow()
                    } else {
                        buf.add(p)
                        cells.add(Cell(ArrayList(buf)))
                        buf.clear()
                        if (p.isRowEnd) flushRow()
                    }
                }
                p.inTable || (inTable && (cells.isNotEmpty() || buf.isNotEmpty())) -> {
                    inTable = true
                    buf.add(p)
                }
                else -> {
                    flushTable()
                    out.add(ParaUnit(p))
                }
            }
        }
        flushTable()
        return out
    }
}
