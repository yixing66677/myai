package com.example.myai.util

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.Locale

/**
 * [DocBinary] 的段落 → 逐页 HTML（A4 竖版），再交给 [DocRenderer] 截成一张张图。
 *
 * 判据照旧：**位置可以不准，字不许被切**。页容器只设 `min-height`、不裁溢出，
 * 一行放不下就换行，排高了整页跟着长，宁可图长一点也不丢字。
 *
 * 表格按 0x07 分单元格、fTtp 分表行还原成真 `<table>`；列宽来自 sprmTDefTable 的列中心线
 * （没拿到就等分）。项目符号只做层级缩进 + 圆点，真实字形（编号/符号字体）不解。
 */
object DocHtml {

    const val KIND = "slides"

    private const val MAX_DOC_BYTES = 80L * 1024 * 1024

    private const val PAGE_W = 900.0
    private const val PAGE_MIN_H = 1273.0
    private const val PAD = 64.0
    private const val CONTENT_W = PAGE_W - PAD * 2
    private const val CONTENT_H = PAGE_MIN_H - PAD * 2

    private const val PT_TO_PX = 96.0 / 72.0
    /** 宽超过这个磅值的位图按「整幅图」处理：独占一行。Word 正文只有 415pt 宽，
     *  照片(295pt) 放不下第二个图形；网页画幅比正文宽，不特殊处理会和椭圆挤在同一行。
     *  小图（图标、行内小图）仍走行内，避免把正文拆散。 */
    private const val BIG_PIC_PT = 200f
    /** 1pt = 20 twip。 */
    private const val TWIP_TO_PX = PT_TO_PX / 20.0

    class Out(val html: String, val pages: Int, val notes: List<String>)

    private sealed class Unit
    private class ParaUnit(val p: DocBinary.Para) : Unit()
    private class Cell(val paras: List<DocBinary.Para>)
    private class RowUnit(val cells: List<Cell>, val centers: IntArray) : Unit()
    private class TableUnit(val rows: List<RowUnit>) : Unit()

    /**
     * 段落流 → 排版单元。表格判定照 [MS-DOC]：0x07 = 单元格结束、PAPX 的 fTtp = 行结束；
     * 单元格里可以有多段（0x0D 结尾），都算当前单元格内容。
     */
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

    fun build(paras: List<DocBinary.Para>, maxPages: Int): Out {
        val list = units(paras)
        val sb = StringBuilder(64 * 1024)
        sb.append(CSS)
        var pages = 0
        var y = 0.0
        val page = StringBuilder()
        var noteOverflow = 0

        fun flush() {
            sb.append("<div class=\"slide\">").append(page).append("</div>")
            page.setLength(0)
            y = 0.0
        }

        for (b in list) {
            if (pages >= maxPages) break
            val h = heightOf(b)
            if (y + h > CONTENT_H && page.isNotEmpty()) {
                flush(); pages++
                if (pages >= maxPages) break
            }
            if (h > CONTENT_H) noteOverflow++
            page.append(blockHtml(b))
            y += h
        }
        if (page.isNotEmpty()) { flush(); pages++ }

        val notes = ArrayList<String>()
        if (noteOverflow > 0) notes.add("$noteOverflow 段超过一页高，那几页会排得比 A4 长（不裁字）")
        if (pages == 0) notes.add("正文是空的")
        return Out(sb.toString(), pages, notes)
    }

    /** 整份 .doc 字节 → 逐页图。阻塞，别在主线调；中间 HTML 落缓存、渲完就删。 */
    fun render(context: Context, bytes: ByteArray, maxPages: Int, budgetMs: Long, log: DocRenderLog): Boolean {
        if (bytes.size > MAX_DOC_BYTES) {
            log.fatal = "这份 .doc 有 ${bytes.size / 1024 / 1024}MB，超过本机排版上限 " +
                "${MAX_DOC_BYTES / 1024 / 1024}MB"
            log.finished.countDown()
            return false
        }
        val out: Out
        val notes = ArrayList<String>()
        try {
            val cf = CompoundFile.open(bytes)
            val doc = DocBinary.open(cf)
            if (doc == null) {
                log.fatal = "这份 .doc 里没有可读的 WordDocument 流（可能是 RTF/Word 2007+ 换了扩展名）"
                log.finished.countDown()
                return false
            }
            notes.addAll(doc.warnings)
            // 图表数据要排进页面本身（页首文字块），不能只放在预览顶部说明里——否则用户看图时以为图表消失了。
            // 图表能画出来时不要再塞「图表背后的数值」文字兜底，WPS 页面上没有这一段。
            val hasVectorChart = doc.paragraphs.any { p ->
                p.spans.any { s ->
                    val u = s.image ?: return@any false
                    u.startsWith("data:image/emf", true) || u.startsWith("data:image/wmf", true)
                }
            }
            val chartText = if (hasVectorChart) null
            else runCatching { AttachmentParser.embeddedSheetText(context, bytes).first }.getOrNull()
            out = doc.html(maxPages, chartText)
            notes.addAll(out.notes)
        } catch (ex: Exception) {
            log.fatal = "本机排 .doc 失败：${ex.message ?: ex.javaClass.simpleName}"
            log.finished.countDown()
            return false
        }
        if (out.pages == 0) {
            log.fatal = "这份 .doc 里一页都没排出来（正文可能是空的）"
            log.finished.countDown()
            return false
        }
        val extra = notes.joinToString(" · ")
        if (extra.isNotEmpty()) log.note = listOfNotNull(log.note, extra).joinToString(" · ")
        val f = File(context.cacheDir, "doc-pages-${System.nanoTime()}.html")
        return try {
            f.writeText(out.html, Charsets.UTF_8)
            log.docBytes = bytes.size.toLong()
            log.log("自绘 HTML ${out.html.length / 1024}KB / ${out.pages} 页")
            DocRenderer.render(context, Uri.fromFile(f), KIND, maxPages, budgetMs, log)
        } finally {
            runCatching { f.delete() }
        }
    }

    // 开头声明 UTF-8：file:// 交给 WebView 时不声明会按 windows-1252 解，中文整篇乱码。
    private val CSS = "<meta charset=\"utf-8\"><style>" +
        ".slide{width:${PAGE_W.toInt()}px;min-height:${PAGE_MIN_H.toInt()}px;" +
        "padding:${PAD.toInt()}px;box-sizing:border-box;background:#fff;margin:0 auto;" +
        "font-family:'Noto Sans CJK SC','Source Han Sans SC','Microsoft YaHei',sans-serif;" +
        "color:#000;font-size:14px;overflow:visible}" +
        ".p{margin:0;line-height:1.55;white-space:pre-wrap;word-wrap:break-word;overflow:visible}" +
        ".dtb{border-collapse:collapse;margin:6px 0;table-layout:fixed;width:100%}" +
        ".dtb td{border:1px solid #7f7f7f;padding:3px 6px;vertical-align:top;box-sizing:border-box;" +
        "font-size:14px}" +
        ".bl{color:#333;margin-right:2px}" +
        "img.inl{display:inline-block;vertical-align:middle;max-width:100%;max-height:340px;" +
        "margin:6px 6px}" +
        "svg.inl{display:inline-block;vertical-align:middle;max-width:100%;max-height:340px;" +
        "margin:6px 6px}" +
        // 位图照片按文档里的真实尺寸显示，并**独占一行**：Word 正文只有 415pt 宽，
        // 照片(295pt)+圆柱(168pt) 本来就不可能同行；页面比正文宽，靠自动换行分不开（实测挤成一行）。
        "img.pic{display:block;max-width:100%;max-height:none;margin:6px 0}" +
        // 图表类 EMF/WMF 按文档主图宽度展示（WPS 里接近整幅宽），不按小行内图缩到 340px 高。
        "img.emf{display:block;width:90%;max-width:90%;max-height:none;margin:6px auto}" +
        "</style>"

    private fun blockHtml(u: Unit): String = when (u) {
        is ParaUnit -> paraHtml(u.p)
        is TableUnit -> tableHtml(u)
        is RowUnit -> tableHtml(TableUnit(listOf(u)))
    }

    /** 真表格：列宽优先用 sprmTDefTable 的列中心线，没拿到就按列数等分。 */
    private fun tableHtml(t: TableUnit): String {
        val cols = maxOf(t.rows.maxOfOrNull { it.cells.size } ?: 0, 1)
        val centers = t.rows.firstOrNull { it.centers.size > 1 }?.centers
        val widths = ArrayList<Double>(cols)
        if (centers != null && centers.size >= cols + 1) {
            for (i in 0 until cols) {
                val w = (centers[minOf(i + 1, centers.size - 1)] - centers[i]) * TWIP_TO_PX
                widths.add(w.coerceIn(24.0, CONTENT_W))
            }
        } else {
            repeat(cols) { widths.add(CONTENT_W / cols) }
        }
        val sb = StringBuilder("<table class=\"dtb\"><tbody>")
        for (row in t.rows) {
            sb.append("<tr>")
            for (i in 0 until cols) {
                sb.append("<td style=\"width:").append(fmt(widths[i])).append("px\">")
                val cell = row.cells.getOrNull(i)
                if (cell == null || cell.paras.all { it.spans.isEmpty() }) sb.append("&nbsp;")
                else cell.paras.forEach { sb.append(paraHtml(it)) }
                sb.append("</td>")
            }
            sb.append("</tr>")
        }
        sb.append("</tbody></table>")
        return sb.toString()
    }

    private fun paraHtml(p: DocBinary.Para): String {
        if (p.spans.isEmpty()) return "<p class=\"p\">&nbsp;</p>"
        val st = StringBuilder("text-align:")
        st.append(if (p.jc == 1) "center" else if (p.jc == 2) "right" else if (p.jc == 3) "justify" else "left")
        val leftPx = p.indLeft * TWIP_TO_PX + maxOf(p.level - 1, 0) * 22.0
        if (leftPx != 0.0) st.append(";padding-left:").append(fmt(leftPx)).append("px")
        if (p.indFirst != 0) st.append(";text-indent:").append(fmt(p.indFirst * TWIP_TO_PX)).append("px")
        if (p.before > 0) st.append(";margin-top:").append(fmt(p.before * TWIP_TO_PX)).append("px")
        if (p.after > 0) st.append(";margin-bottom:").append(fmt(p.after * TWIP_TO_PX)).append("px")
        val bullet = if (p.level > 0) "<span class=\"bl\">&#8226;</span>" else ""
        return "<p class=\"p\" style=\"$st\">$bullet${spanHtml(p.spans)}</p>"
    }

    private fun spanHtml(spans: List<DocBinary.Span>): String {
        val sb = StringBuilder()
        for (s in spans) {
            if (s.image != null) {
                if (s.image.startsWith("data:image/svg+xml;base64,")) {
                    // SVG 直接内联：html2canvas 把 SVG data URI 当 <img> 时会重算内在尺寸，圆柱会被框进方块。
                    val svg = runCatching {
                        String(java.util.Base64.getDecoder().decode(s.image.substringAfter(',')), Charsets.UTF_8)
                    }.getOrNull()
                    if (svg != null) {
                        val id = "g${System.identityHashCode(s.image).toUInt()}"
                        sb.append(svg.replace("id=\"cyl\"", "id=\"$id\"").replace("url(#cyl)", "url(#$id)"))
                            .append("")
                        continue
                    }
                }
                val emf = s.image.startsWith("data:image/emf", true) || s.image.startsWith("data:image/wmf", true)
                // 尺寸来自 PICF/FSPA（磅）：不写死尺寸的话浏览器只能按图片自身像素铺，
                // 照片会被 max-height:340px 压小，比 WPS 小一大截。
                val wPx = s.imageWidth?.takeIf { it > 2f }?.let { fmt(it * PT_TO_PX) }
                val hPx = s.imageMaxHeight?.takeIf { it > 2.0 }?.let { fmt(it * PT_TO_PX) }
                val sizing = when {
                    wPx != null && hPx != null -> " style=\"width:${wPx}px;height:${hPx}px;\""
                    wPx != null -> " style=\"width:${wPx}px;height:auto;\""
                    else -> ""
                }
                val cls = if (emf) "inl emf"
                else if (sizing.isNotEmpty() && (s.imageWidth ?: 0f) > BIG_PIC_PT) "inl pic" else "inl"
                sb.append("<img class=\"").append(cls).append("\"").append(sizing).append(" src=\"")
                    .append(webImageSrc(s.image)).append("\">")
                continue
            }
            if (s.text.isEmpty()) continue
            val st = StringBuilder()
            if (s.bold) st.append("font-weight:bold;")
            if (s.italic) st.append("font-style:italic;")
            if (s.size != 10.5) st.append("font-size:").append(fmt(s.size * PT_TO_PX)).append("px;")
            if (s.color != null) st.append("color:#").append(hex(s.color)).append(';')
            if (st.isEmpty()) sb.append(esc(s.text))
            else sb.append("<span style=\"$st\">").append(esc(s.text)).append("</span>")
        }
        return sb.toString()
    }

    /**
     * WebView 不认识 EMF/WMF：文档里的 MS Graph 柱状图就是 EMF，直接 `<img>` 会整张消失。
     * 先在本机用同一套矢量解码器转成 PNG data URI，再交给页面。
     */
    private fun webImageSrc(uri: String): String {
        val emf = uri.startsWith("data:image/emf", true)
        val wmf = uri.startsWith("data:image/wmf", true)
        if (!emf && !wmf) return uri
        val bitmaps = ArrayList<Bitmap>(1)
        return try {
            val bmp = DocCanvasRenderer.decodeImage(uri, 1400, 1000, bitmaps)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray())
        } catch (e: Exception) {
            uri
        } finally {
            bitmaps.forEach { runCatching { it.recycle() } }
        }
    }

    // ---------- 高度估算：只为分页，多算不丢字（页只长不裁） ----------

    private fun heightOf(u: Unit): Double = when (u) {
        is ParaUnit -> paraHeight(u.p)
        is TableUnit -> tableHeight(u)
        is RowUnit -> tableHeight(TableUnit(listOf(u)))
    }

    private fun tableHeight(t: TableUnit): Double {
        var h = 10.0
        for (row in t.rows) {
            val cols = maxOf(row.cells.size, 1)
            val centers = row.centers
            var rowH = 20.0
            for (i in 0 until cols) {
                val w = if (centers.size >= cols + 1)
                    ((centers[minOf(i + 1, centers.size - 1)] - centers[i]) * TWIP_TO_PX).coerceAtLeast(40.0)
                else CONTENT_W / cols
                val cell = row.cells.getOrNull(i) ?: continue
                var lines = 1
                for (p in cell.paras) lines += estLines(p.spans, 14.0, w - 12)
                rowH = maxOf(rowH, lines * 14.0 * 1.55 + 8)
            }
            h += rowH
        }
        return h
    }

    private fun paraHeight(p: DocBinary.Para): Double {
        var h = 0.0
        var imageH = 0.0
        var blockH = 0.0
        var sizePx = 10.5 * PT_TO_PX
        for (s in p.spans) {
            if (s.image != null) {
                // 行内图形并排，高度取最大；块级图（图表 EMF/带真实尺寸的位图）各占一行，逐张累加。
                val u = s.image
                val block = u.startsWith("data:image/emf", true) || u.startsWith("data:image/wmf", true) ||
                    (!u.startsWith("data:image/svg+xml;base64,") && (s.imageWidth ?: 0f) > BIG_PIC_PT)
                val hh = imageHeight(s)
                if (block) blockH += hh else imageH = maxOf(imageH, hh)
                continue
            }
            sizePx = maxOf(sizePx, s.size * PT_TO_PX)
        }
        val width = CONTENT_W - p.indLeft * TWIP_TO_PX - maxOf(p.level - 1, 0) * 22.0
        val lines = estLines(p.spans, sizePx, maxOf(80.0, width))
        h += imageH + blockH + lines * sizePx * 1.55
        h += p.before * TWIP_TO_PX + p.after * TWIP_TO_PX
        return maxOf(h, sizePx * 1.55)
    }

    /** 优先用 PICF/FSPA 的真实磅值；SVG 图形按自身声明高度；都没有沿用每段 340px 的口径。 */
    private fun imageHeight(s: DocBinary.Span): Double {
        val uri = s.image ?: return 20.0
        val real = s.imageMaxHeight?.takeIf { it > 2.0 }?.let { it * PT_TO_PX }
        if (uri.startsWith("data:image/svg+xml;base64,")) {
            val xml = runCatching {
                String(java.util.Base64.getDecoder().decode(uri.substringAfter(',')), Charsets.UTF_8)
            }.getOrNull()
            val h = xml?.let { Regex("height=\"(\\d+(?:\\.\\d+)?)\"").find(it)?.groupValues?.get(1)?.toDoubleOrNull() }
            if (h != null && h > 0) return h
            return real ?: 340.0
        }
        return real ?: 340.0
    }

    private fun estLines(spans: List<DocBinary.Span>, sizePx: Double, width: Double): Int {
        var lines = 1
        var w = 0.0
        for (s in spans) {
            if (s.image != null) continue
            val fs = if (s.size * PT_TO_PX > 0) s.size * PT_TO_PX else sizePx
            for (ch in s.text) {
                if (ch == '\n') { lines++; w = 0.0; continue }
                val cw = fs * if (ch.code > 0x2E80 || ch == '\t') 1.0 else 0.55
                if (w + cw > width && w > 0) { lines++; w = cw } else w += cw
            }
        }
        return lines
    }

    // ---------- 小工具 ----------

    private fun fmt(v: Double): String = String.format(Locale.US, "%.1f", v)

    private fun hex(c: Int): String = String.format(Locale.US, "%06X", c and 0xFFFFFF)

    private fun esc(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (ch in s) when (ch) {
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            '&' -> sb.append("&amp;")
            '"' -> sb.append("&quot;")
            else -> sb.append(ch)
        }
        return sb.toString()
    }
}