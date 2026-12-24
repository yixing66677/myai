package com.example.myai.util

import android.graphics.Bitmap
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
import android.text.style.LineHeightSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import org.w3c.dom.Element
import java.util.IdentityHashMap
import kotlin.math.max
import kotlin.math.min

object DocxTableRenderer {

    private const val DEFAULT_PX_PER_PT = 3.2f
    private const val TWIP_TO_PT = 0.05f

    data class Image(
        val bitmap: Bitmap,
        val widthPt: Float,
        val heightPt: Float = bitmap.height / DEFAULT_PX_PER_PT,
        val alignment: Int = 1,
        val indentPt: Float = 0f
    )

    internal enum class RowHeightRule { AUTO, AT_LEAST, EXACT }

    internal data class PreparedCell(
        val paras: List<DocBinary.Para>,
        val startColumn: Int,
        val span: Int,
        val vMerge: Int,
        val fill: Int?,
        val valign: Int,
        val hasContent: Boolean,
        val marginLeftPt: Float,
        val marginRightPt: Float,
        val marginTopPt: Float,
        val marginBottomPt: Float
    )

    internal data class PreparedRow(
        val cells: List<PreparedCell>,
        val minHeightPt: Float,
        val heightRule: RowHeightRule
    )

    internal data class PreparedTable(
        val rows: List<PreparedRow>,
        val columnWidthsPt: FloatArray,
        val contentWidthPt: Float,
        val alignment: Int,
        val indentPt: Float
    )

    private data class CellParagraph(
        val layout: StaticLayout,
        val beforePx: Float,
        val afterPx: Float
    )

    private data class CellLayouts(
        val paragraphs: List<CellParagraph>,
        val bitmaps: List<Bitmap>
    ) {
        val height: Float
            get() = paragraphs.sumOf { (it.beforePx + it.layout.height + it.afterPx).toDouble() }.toFloat()
    }

    private data class MergeStart(val row: Int, val endRow: Int, val cell: PreparedCell)

    internal fun prepare(
        table: Element,
        rels: Map<String, String>,
        pkg: OoxmlPackage,
        numbering: DocxCanvasRenderer.Numbering,
        counters: MutableMap<String, IntArray>,
        notes: MutableList<String>,
        contentWidthPt: Float,
        styles: DocxStyleSheet = DocxStyleSheet.empty()
    ): PreparedTable {
        val tblPr = table.child("tblPr")
        val tableMar = tblPr?.child("tblCellMar")
        val defaultLeft = marginTwips(tableMar?.child("left"), 108) * TWIP_TO_PT
        val defaultRight = marginTwips(tableMar?.child("right"), 108) * TWIP_TO_PT
        val defaultTop = marginTwips(tableMar?.child("top"), 0) * TWIP_TO_PT
        val defaultBottom = marginTwips(tableMar?.child("bottom"), 0) * TWIP_TO_PT

        val rows = table.children("tr").map { row ->
            val trPr = row.child("trPr")
            val height = trPr?.child("trHeight")
            val minHeightPt = height?.attrInt("val", 0)?.coerceAtLeast(0)?.times(TWIP_TO_PT) ?: 0f
            val rule = when (height?.attr("hRule")?.lowercase()) {
                "exact" -> RowHeightRule.EXACT
                "atleast" -> RowHeightRule.AT_LEAST
                else -> RowHeightRule.AT_LEAST
            }
            val cells = ArrayList<PreparedCell>()
            var column = 0
            for (tc in row.children("tc")) {
                val tcPr = tc.child("tcPr")
                val span = tcPr?.child("gridSpan")?.attrInt("val", 1)?.coerceAtLeast(1) ?: 1
                val vm = tcPr?.child("vMerge")
                val vMerge = when {
                    vm == null -> 0
                    vm.attr("val").equals("restart", ignoreCase = true) -> 1
                    else -> 2
                }
                val paras = tc.children("p").flatMap {
                    DocxCanvasRenderer.parseParagraph(it, rels, pkg, numbering, counters, notes, false, styles)
                }
                val fill = tcPr?.child("shd")?.attr("fill")?.takeIf { it.length == 6 }?.let {
                    runCatching { it.toLong(16).toInt() or 0xFF000000.toInt() }.getOrNull()
                }
                val valign = when (tcPr?.child("vAlign")?.attr("val")?.lowercase()) {
                    "center" -> 1
                    "bottom" -> 2
                    else -> 0
                }
                val tcMar = tcPr?.child("tcMar")
                cells.add(PreparedCell(
                    paras = paras,
                    startColumn = column,
                    span = span,
                    vMerge = vMerge,
                    fill = fill,
                    valign = valign,
                    hasContent = paras.any { p -> p.spans.any { !it.text.isBlank() || it.image != null || it.imageBitmap != null } },
                    marginLeftPt = marginTwips(tcMar?.child("left"), (defaultLeft / TWIP_TO_PT).toInt()) * TWIP_TO_PT,
                    marginRightPt = marginTwips(tcMar?.child("right"), (defaultRight / TWIP_TO_PT).toInt()) * TWIP_TO_PT,
                    marginTopPt = marginTwips(tcMar?.child("top"), (defaultTop / TWIP_TO_PT).toInt()) * TWIP_TO_PT,
                    marginBottomPt = marginTwips(tcMar?.child("bottom"), (defaultBottom / TWIP_TO_PT).toInt()) * TWIP_TO_PT
                ))
                column += span
            }
            PreparedRow(cells, minHeightPt, rule)
        }

        val grid = table.child("tblGrid")?.children("gridCol").orEmpty()
        val cols = maxOf(grid.size, rows.maxOfOrNull { r -> r.cells.sumOf { it.span } } ?: 0, 1)
        val tblW = tblPr?.child("tblW")
        val tblWType = tblW?.attr("type")?.lowercase().orEmpty()
        val tblWValue = tblW?.attrInt("w", 0) ?: 0
        val gridSumPt = grid.sumOf { it.attrInt("w", 0).coerceAtLeast(0).toDouble() }.toFloat() * TWIP_TO_PT
        val preferredWidthPt = when (tblWType) {
            "pct" -> contentWidthPt.coerceAtLeast(1f) * tblWValue.coerceIn(0, 5000) / 5000f
            "dxa" -> tblWValue.coerceAtLeast(0) * TWIP_TO_PT
            else -> gridSumPt.takeIf { it > 0f } ?: contentWidthPt.coerceAtLeast(1f)
        }
        val widths = FloatArray(cols)
        if (grid.size == cols && grid.isNotEmpty()) {
            val raw = FloatArray(cols) { grid[it].attrInt("w", 0).coerceAtLeast(1).toFloat() }
            val sum = raw.sum()
            val scale = if (preferredWidthPt > 0f && sum > 0f) preferredWidthPt / sum else 1f
            for (i in 0 until cols) widths[i] = (raw[i] * scale).coerceAtLeast(0.5f)
        } else {
            val each = (preferredWidthPt.coerceAtLeast(1f) / cols).coerceAtLeast(0.5f)
            for (i in 0 until cols) widths[i] = each
        }
        // 表格只是略宽于正文时，按 Word/WPS 的做法等比压回正文宽；
        // 否则 columnGroups 会因为超出 2% 就把整表按列拆成多条，造成左右两栏串行。
        val fitLimit = contentWidthPt.coerceAtLeast(1f)
        val widthsSum = widths.sum()
        if (widthsSum > fitLimit * 1.005f && widthsSum <= fitLimit * 1.5f) {
            val fit = fitLimit / widthsSum
            for (i in 0 until cols) widths[i] = widths[i] * fit
        }
        val alignment = when (tblPr?.child("jc")?.attr("val")?.lowercase()) {
            "left" -> 0
            "right" -> 2
            else -> 1
        }
        val indent = tblPr?.child("tblInd")
        val indentPt = if (indent?.attr("type")?.equals("dxa", ignoreCase = true) == true) {
            indent.attrInt("w", 0) * TWIP_TO_PT
        } else 0f
        return PreparedTable(rows, widths, contentWidthPt.coerceAtLeast(1f), alignment, indentPt)
    }

    internal fun render(
        table: Element,
        rels: Map<String, String>,
        pkg: OoxmlPackage,
        numbering: DocxCanvasRenderer.Numbering,
        counters: MutableMap<String, IntArray>,
        notes: MutableList<String>,
        contentWidthPt: Float,
        maxHeightPt: Float,
        styles: DocxStyleSheet = DocxStyleSheet.empty()
    ): List<Image> {
        val prepared = prepare(table, rels, pkg, numbering, counters, notes, contentWidthPt, styles)
        val out = ArrayList<Image>()
        renderEach(prepared, maxHeightPt, DEFAULT_PX_PER_PT) {
            out.add(it)
            true
        }
        return out
    }

    internal fun renderEach(
        table: PreparedTable,
        maxHeightPt: Float,
        pxPerPt: Float = DEFAULT_PX_PER_PT,
        emit: (Image) -> Boolean
    ) {
        if (table.rows.isEmpty()) return
        val scale = pxPerPt.coerceAtLeast(0.5f)
        val maxHeightPx = (maxHeightPt.coerceAtLeast(1f) * scale).toInt().coerceAtLeast(1)
        val spans = ArrayList<Pair<Int, Int>>()
        for (row in table.rows) {
            for (cell in row.cells) spans.add(cell.startColumn to cell.startColumn + cell.span)
        }
        val groups = columnGroups(table.columnWidthsPt, spans, table.contentWidthPt)
        val rowHeights = measureRowHeights(table, scale)
        for ((start, end) in groups) {
            if (!renderGroup(table, rowHeights, start, end, scale, maxHeightPx, emit)) return
        }
    }

    internal fun columnGroups(
        widths: FloatArray,
        spans: List<Pair<Int, Int>>,
        maxWidth: Float
    ): List<Pair<Int, Int>> {
        if (widths.isEmpty()) return emptyList()
        val limit = maxWidth.coerceAtLeast(1f)
        if (widths.sum() <= limit * 1.02f) return listOf(0 to widths.size)
        val out = ArrayList<Pair<Int, Int>>()
        var start = 0
        while (start < widths.size) {
            var end = start
            var sum = 0f
            while (end < widths.size && sum + widths[end] <= limit) {
                sum += widths[end]
                end++
            }
            if (end == start) end = start + 1
            if (end < widths.size) {
                val crossing = spans.filter { it.first < end && it.second > end }
                if (crossing.isNotEmpty()) {
                    val needed = crossing.maxOf { it.second }.coerceAtMost(widths.size)
                    val extended = (start until needed).sumOf { widths[it].toDouble() }.toFloat()
                    if (extended <= limit * 1.35f) end = needed
                }
            }
            if (end <= start) end = start + 1
            out.add(start to end)
            start = end
        }
        return out
    }

    internal fun resolveRowHeight(
        minHeightPt: Float,
        contentHeightPt: Float,
        rule: RowHeightRule
    ): Float = when (rule) {
        RowHeightRule.EXACT -> minHeightPt.coerceAtLeast(0f)
        RowHeightRule.AT_LEAST -> max(minHeightPt.coerceAtLeast(0f), contentHeightPt.coerceAtLeast(0f))
        RowHeightRule.AUTO -> contentHeightPt.coerceAtLeast(0f)
    }

    internal fun verticalChunks(heights: FloatArray, maxHeight: Float): List<Pair<Int, Int>> {
        if (heights.isEmpty()) return emptyList()
        val limit = maxHeight.coerceAtLeast(1f)
        val out = ArrayList<Pair<Int, Int>>()
        var start = 0
        while (start < heights.size) {
            var end = start
            var used = 0f
            while (end < heights.size && (end == start || used + heights[end] <= limit)) {
                used += heights[end].coerceAtLeast(0f)
                end++
            }
            if (end == start) end = start + 1
            out.add(start to end)
            start = end
        }
        return out
    }

    private fun measureRowHeights(table: PreparedTable, pxPerPt: Float): FloatArray {
        val heights = FloatArray(table.rows.size)
        val mergeNeeds = HashMap<Pair<Int, Int>, Float>()
        for (ri in table.rows.indices) {
            val row = table.rows[ri]
            if (row.heightRule == RowHeightRule.EXACT) {
                heights[ri] = (row.minHeightPt * pxPerPt).coerceAtLeast(1f)
                continue
            }
            var content = 0f
            for (cell in row.cells) {
                if (cell.vMerge == 2) continue
                val widthPt = (cell.startColumn until cell.startColumn + cell.span)
                    .sumOf { table.columnWidthsPt[it].toDouble() }.toFloat()
                val layouts = buildCellLayouts(cell, widthPt, pxPerPt)
                val needed = layouts.height + (cell.marginTopPt + cell.marginBottomPt) * pxPerPt
                content = max(content, needed)
                if (cell.vMerge == 1) mergeNeeds[ri to cell.startColumn] = needed
                recycleLayouts(layouts)
            }
            val minHeight = row.minHeightPt * pxPerPt
            heights[ri] = when (row.heightRule) {
                RowHeightRule.EXACT -> minHeight.coerceAtLeast(1f)
                RowHeightRule.AT_LEAST -> maxOf(minHeight, content, 14f * pxPerPt)
                RowHeightRule.AUTO -> maxOf(content, 14f * pxPerPt)
            }
        }
        for ((key, needed) in mergeNeeds) {
            val ri = key.first
            val row = table.rows[ri]
            val cell = row.cells.first { it.startColumn == key.second && it.vMerge == 1 }
            var end = ri + 1
            while (end < table.rows.size && hasContinue(table.rows[end], cell.startColumn)) end++
            val have = (ri until end).sumOf { heights[it].toDouble() }.toFloat()
            if (needed > have) {
                val eligible = (ri until end).filter { table.rows[it].heightRule != RowHeightRule.EXACT }
                if (eligible.isEmpty()) {
                    heights[end - 1] += needed - have
                } else {
                    val add = (needed - have) / eligible.size
                    for (index in eligible) heights[index] += add
                }
            }
        }
        return heights
    }

    private fun renderGroup(
        table: PreparedTable,
        rowHeights: FloatArray,
        groupStart: Int,
        groupEnd: Int,
        pxPerPt: Float,
        maxHeightPx: Int,
        emit: (Image) -> Boolean
    ): Boolean {
        val cols = groupEnd - groupStart
        if (cols <= 0) return true
        val widths = FloatArray(cols) { table.columnWidthsPt[groupStart + it] * pxPerPt }
        val widthPx = widths.sum().toInt().coerceAtLeast(1)
        val groupWidthPt = (groupStart until groupEnd).sumOf { table.columnWidthsPt[it].toDouble() }.toFloat()
        val groupStartPx = (0 until groupStart).sumOf { table.columnWidthsPt[it].toDouble() }.toFloat() * pxPerPt
        val rowTops = FloatArray(rowHeights.size + 1)
        for (i in rowHeights.indices) rowTops[i + 1] = rowTops[i] + rowHeights[i]
        val layoutCache = IdentityHashMap<PreparedCell, CellLayouts>()
        val merges = ArrayList<MergeStart>()
        for (ri in table.rows.indices) {
            for (cell in table.rows[ri].cells) {
                if (cell.vMerge != 1) continue
                val endCol = cell.startColumn + cell.span
                if (endCol <= groupStart || cell.startColumn >= groupEnd) continue
                var endRow = ri + 1
                while (endRow < table.rows.size && hasContinue(table.rows[endRow], cell.startColumn)) endRow++
                merges.add(MergeStart(ri, endRow, cell))
            }
        }
        fun layouts(cell: PreparedCell): CellLayouts = layoutCache.getOrPut(cell) {
            val widthPt = (cell.startColumn until cell.startColumn + cell.span)
                .sumOf { table.columnWidthsPt[it].toDouble() }.toFloat()
            buildCellLayouts(cell, widthPt, pxPerPt)
        }
        try {
            for ((a, b) in verticalChunks(rowHeights, maxHeightPx.toFloat())) {
                val chunkTop = rowTops[a]
                val natural = rowTops[b] - chunkTop
                val bmp = Bitmap.createBitmap(widthPx, natural.toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                for (ri in a until b) {
                    for (cell in table.rows[ri].cells) {
                        if (cell.vMerge != 0) continue
                        val endCol = cell.startColumn + cell.span
                        if (endCol <= groupStart || cell.startColumn >= groupEnd) continue
                        drawCell(
                            c, cell, layouts(cell), table.columnWidthsPt, rowTops,
                            ri, ri + 1, chunkTop, natural, groupStart, groupEnd,
                            groupStartPx, pxPerPt, widthPx.toFloat()
                        )
                    }
                }
                for (merge in merges) {
                    if (merge.endRow <= a || merge.row >= b) continue
                    drawCell(
                        c, merge.cell, layouts(merge.cell), table.columnWidthsPt, rowTops,
                        merge.row, merge.endRow, chunkTop, natural, groupStart, groupEnd,
                        groupStartPx, pxPerPt, widthPx.toFloat()
                    )
                }
                if (natural <= maxHeightPx) {
                    if (!emit(Image(bmp, groupWidthPt, natural / pxPerPt, table.alignment, table.indentPt))) return false
                } else {
                    var sy = 0
                    while (sy < bmp.height) {
                        val h = minOf(maxHeightPx, bmp.height - sy)
                        if (!emit(Image(Bitmap.createBitmap(bmp, 0, sy, bmp.width, h), groupWidthPt, h / pxPerPt, table.alignment, table.indentPt))) {
                            bmp.recycle()
                            return false
                        }
                        sy += h
                    }
                    bmp.recycle()
                }
            }
        } finally {
            layoutCache.values.forEach { recycleLayouts(it) }
        }
        return true
    }

    private fun chunkHasContent(
        table: PreparedTable,
        rowStart: Int,
        rowEnd: Int,
        groupStart: Int,
        groupEnd: Int
    ): Boolean {
        for (ri in rowStart until rowEnd) {
            for (cell in table.rows[ri].cells) {
                val end = cell.startColumn + cell.span
                if (end <= groupStart || cell.startColumn >= groupEnd) continue
                val contentCell = if (cell.vMerge == 2) mergedAnchor(table, ri, cell.startColumn) ?: cell else cell
                if (contentCell.fill != null && contentCell.fill != Color.WHITE) return true
                if (contentCell.hasContent) return true
            }
        }
        return false
    }

    private fun mergedAnchor(table: PreparedTable, rowIndex: Int, column: Int): PreparedCell? {
        for (ri in rowIndex - 1 downTo 0) {
            val cell = table.rows[ri].cells.firstOrNull { it.startColumn == column && it.vMerge == 1 } ?: continue
            return cell
        }
        return null
    }

    private fun drawCell(
        c: Canvas,
        cell: PreparedCell,
        cellLayouts: CellLayouts,
        columnWidthsPt: FloatArray,
        rowTops: FloatArray,
        rowStart: Int,
        rowEnd: Int,
        chunkTop: Float,
        chunkHeight: Float,
        groupStart: Int,
        groupEnd: Int,
        groupStartPx: Float,
        pxPerPt: Float,
        groupWidthPx: Float
    ) {
        val fullLeft = (0 until cell.startColumn).sumOf { columnWidthsPt[it].toDouble() }.toFloat() * pxPerPt - groupStartPx
        val fullWidth = (cell.startColumn until cell.startColumn + cell.span)
            .sumOf { columnWidthsPt[it].toDouble() }.toFloat() * pxPerPt
        val fullTop = rowTops[rowStart] - chunkTop
        val fullHeight = rowTops[rowEnd] - rowTops[rowStart]
        val fullRect = RectF(fullLeft, fullTop, fullLeft + fullWidth, fullTop + fullHeight)
        val visible = RectF(
            maxOf(fullRect.left, 0f),
            maxOf(fullRect.top, 0f),
            minOf(fullRect.right, groupWidthPx),
            minOf(fullRect.bottom, chunkHeight)
        )
        if (visible.isEmpty) return
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cell.fill ?: Color.WHITE }
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(60, 60, 60)
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
        }
        c.save()
        c.clipRect(visible)
        c.drawRect(fullRect, fill)
        c.drawRect(fullRect, border)
        val total = cellLayouts.height
        var y = when (cell.valign) {
            1 -> fullRect.top + (fullRect.height() - total) / 2f
            2 -> fullRect.bottom - cell.marginBottomPt * pxPerPt - total
            else -> fullRect.top + cell.marginTopPt * pxPerPt
        }
        val x = fullRect.left + cell.marginLeftPt * pxPerPt
        for (paragraph in cellLayouts.paragraphs) {
            y += paragraph.beforePx
            c.save()
            c.translate(x, y)
            paragraph.layout.draw(c)
            c.restore()
            y += paragraph.layout.height + paragraph.afterPx
        }
        c.restore()
    }

    private fun buildCellLayouts(cell: PreparedCell, widthPt: Float, pxPerPt: Float): CellLayouts {
        val out = ArrayList<CellParagraph>()
        val bitmaps = ArrayList<Bitmap>()
        val width = ((widthPt - cell.marginLeftPt - cell.marginRightPt) * pxPerPt).toInt().coerceAtLeast(20)
        for (p in cell.paras) {
            val ss = SpannableStringBuilder()
            var maxSize = p.defaultSize.takeIf { it > 0.0 } ?: 11.0
            for (s in p.spans) {
                if (s.image != null || s.imageBitmap != null) {
                    val bmp = decodeCellImage(s, width, (700f * pxPerPt).toInt(), pxPerPt, bitmaps)
                    val start = ss.length
                    ss.append("\uFFFC")
                    ss.setSpan(ImageSpan(bmp, ImageSpan.ALIGN_BOTTOM), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    continue
                }
                if (s.text.isEmpty()) continue
                val start = ss.length
                ss.append(s.text)
                maxSize = max(maxSize, s.size)
                ss.setSpan(AbsoluteSizeSpan((s.size * pxPerPt).toInt().coerceAtLeast(8), true), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                val style = (if (s.bold) Typeface.BOLD else 0) or (if (s.italic) Typeface.ITALIC else 0)
                val family = s.fontName?.takeIf { it.isNotBlank() }
                if (family != null) {
                    if (style != 0) {
                        ss.setSpan(FontFamilyStyleSpan(family, style), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } else {
                        ss.setSpan(TypefaceSpan(family), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                } else if (style != 0) {
                    ss.setSpan(StyleSpan(style), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                s.color?.let { ss.setSpan(ForegroundColorSpan(it or 0xFF000000.toInt()), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE) }
                if (s.underline) {
                    ss.setSpan(UnderlineSpan(), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            if (ss.isEmpty()) {
                val start = ss.length
                val ds = (p.defaultSize.takeIf { it > 0.0 } ?: 11.0).coerceAtLeast(8.0)
                maxSize = max(maxSize, ds)
                ss.append(" ")
                ss.setSpan(AbsoluteSizeSpan((ds * pxPerPt).toInt().coerceAtLeast(8), true), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val align = when (p.jc) {
                1 -> Layout.Alignment.ALIGN_CENTER
                2 -> Layout.Alignment.ALIGN_OPPOSITE
                else -> Layout.Alignment.ALIGN_NORMAL
            }
            val desiredLinePx = (p.lineHeightPt.takeIf { it > 0f }?.times(pxPerPt)
                ?: ((maxSize * 1.15 * (if (p.lineSpacingMult > 0f) p.lineSpacingMult else 1.15f)).toFloat() * pxPerPt))
                .toInt().coerceAtLeast(8)
            if (p.spans.none { it.image != null || it.imageBitmap != null }) {
                ss.setSpan(FixedCellLineHeightSpan(desiredLinePx), 0, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val builder = StaticLayout.Builder.obtain(
                ss, 0, ss.length,
                TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    isSubpixelText = true
                    textSize = maxSize.toFloat() * pxPerPt
                    color = Color.BLACK
                },
                width
            ).setAlignment(align)
            if (p.spans.any { it.image != null || it.imageBitmap != null }) {
                builder.setLineSpacing(0f, 1.15f)
            } else {
                builder.setLineSpacing(0f, 1f).setIncludePad(false)
                if (p.jc == 3) builder.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
            }
            val layout = builder.build()
            out.add(CellParagraph(layout, p.before * TWIP_TO_PT * pxPerPt, p.after * TWIP_TO_PT * pxPerPt))
        }
        return CellLayouts(out, bitmaps)
    }

    private class FixedCellLineHeightSpan(private val height: Int) : LineHeightSpan {
        override fun chooseHeight(
            text: CharSequence?, start: Int, end: Int, spanstartv: Int, lineHeight: Int,
            fm: Paint.FontMetricsInt
        ) {
            if (height <= 0) return
            val have = fm.descent - fm.ascent
            if (have > 0) {
                val ratio = height.toFloat() / have
                fm.ascent = (fm.ascent * ratio).toInt()
                fm.descent = fm.ascent + height
                fm.top = fm.ascent
                fm.bottom = fm.descent
            } else {
                fm.ascent = -height
                fm.descent = 0
                fm.top = -height
                fm.bottom = 0
            }
        }
    }

    private fun decodeCellImage(
        span: DocBinary.Span,
        maxWidth: Int,
        maxHeight: Int,
        pxPerPt: Float,
        recycle: MutableList<Bitmap>
    ): Bitmap {
        val decoded = if (span.imageBitmap != null) span.imageBitmap else {
            DocCanvasRenderer.decodeImage(span.image!!, maxWidth, maxHeight, recycle)
        }
        val targetW = (span.imageWidth?.let { it * pxPerPt }?.toInt() ?: maxWidth).coerceIn(1, maxWidth)
        val targetH = (span.imageMaxHeight?.let { it.toFloat() * pxPerPt }?.toInt() ?: maxHeight).coerceIn(1, maxHeight)
        val scale = minOf(targetW.toFloat() / decoded.width, targetH.toFloat() / decoded.height)
        // 单元格排版在 px 空间里，ImageSpan 取的是「像素 × 160 ÷ 位图密度」；
        // 不钉 density 的话由 createBitmap/createScaledBitmap 出来的图会带设备密度，被缩成 1/3.5 的小坨。
        if (scale >= 0.999f) return DocCanvasRenderer.drawWidthPt(decoded, decoded.width.toFloat())
        val scaled = Bitmap.createScaledBitmap(
            decoded,
            (decoded.width * scale).toInt().coerceAtLeast(1),
            (decoded.height * scale).toInt().coerceAtLeast(1),
            true
        )
        if (span.imageBitmap == null && decoded !in recycle) decoded.recycle()
        recycle.add(scaled)
        return DocCanvasRenderer.drawWidthPt(scaled, scaled.width.toFloat())
    }

    private fun recycleLayouts(layouts: CellLayouts) {
        layouts.bitmaps.forEach { runCatching { it.recycle() } }
    }

    private fun hasContinue(row: PreparedRow, col: Int): Boolean =
        row.cells.any { it.startColumn == col && it.vMerge == 2 }

    private fun marginTwips(element: Element?, default: Int): Int =
        element?.attrInt("w", default)?.coerceAtLeast(0) ?: default
}
