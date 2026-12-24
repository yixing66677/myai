package com.example.myai.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import com.caverock.androidsvg.SVG
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Collections
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

object PptxCanvasRenderer {

    data class Result(val pages: Map<Int, ByteArray>, val unsupported: Map<Int, String>, val notes: List<String>)

    private data class Theme(
        val colors: Map<String, Int>,
        val majorFont: String,
        val minorFont: String,
        val clrMap: Map<String, String>,
        val textStyles: Map<String, Map<Int, Element>>
    )

    private data class Placeholder(val type: String, val idx: Int, val rect: RectF)
    private data class GroupXfrm(val offX: Float, val offY: Float, val extX: Float, val extY: Float, val chX: Float, val chY: Float, val chW: Float, val chH: Float)

    private class IndentSpan(private val first: Int, private val rest: Int) : LeadingMarginSpan {
        override fun getLeadingMargin(firstLine: Boolean): Int = if (firstLine) first else rest
        override fun drawLeadingMargin(canvas: Canvas?, paint: Paint?, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int, text: CharSequence?, start: Int, end: Int, first: Boolean, layout: Layout?) = Unit
    }

    fun render(bytes: ByteArray, maxPages: Int, longEdge: Int = 1802): Result {
        val pkg = OoxmlPackage.open(bytes)
        val presentation = pkg.xml("ppt/presentation.xml") ?: error("缺少 ppt/presentation.xml")
        val size = presentation.documentElement.child("sldSz") ?: error("PPTX 缺少幻灯片尺寸")
        val slideW = size.attrLong("cx", 9144000) / 12700f
        val slideH = size.attrLong("cy", 6858000) / 12700f
        val presRels = pkg.relationships("ppt/presentation.xml")
        val slidePaths = LinkedHashMap<String, String>()
        presentation.documentElement.child("sldIdLst")?.children("sldId")?.forEach { id ->
            val rid = id.attr("r:id").ifBlank { id.attr("id") }
            presRels[rid]?.let { slidePaths[id.attr("id")] = it }
        }
        if (slidePaths.isEmpty()) {
            pkg.bytes("ppt/slides/slide1.xml")
            val names = generateSequence(1) { it + 1 }.map { "ppt/slides/slide$it.xml" }.takeWhile { pkg.has(it) }.toList()
            names.forEachIndexed { i, p -> slidePaths[(i + 1).toString()] = p }
        }
        val theme = themeOf(pkg)
        val k = longEdge / maxOf(slideW, slideH)
        val out = LinkedHashMap<Int, ByteArray>()
        val bad = LinkedHashMap<Int, String>()
        val notes = ArrayList<String>()
        for ((index, path) in slidePaths.values.withIndex()) {
            if (index >= maxPages) { notes.add("达到页数上限，后面的幻灯片没有排成图片"); break }
            val slide = pkg.xml(path) ?: continue
            val rels = pkg.relationships(path)
            val layoutPath = rels.values.firstOrNull { it.contains("slideLayouts/") }
            val layout = layoutPath?.let { pkg.xml(it) }
            val layoutRels = layoutPath?.let { pkg.relationships(it) }.orEmpty()
            val masterPath = layoutRels.values.firstOrNull { it.contains("slideMasters/") }
            val master = masterPath?.let { pkg.xml(it) }
            val placeholders = buildPlaceholders(layout, master)
            val bmp = Bitmap.createBitmap((slideW * k).toInt().coerceAtLeast(1), (slideH * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.scale(k, k)
            c.drawColor(Color.WHITE)
            try {
                drawBackground(c, slide, layout, master, pkg, rels, layoutRels, theme, RectF(0f, 0f, slideW, slideH))
                master?.documentElement?.child("cSld")?.child("spTree")?.let { renderSpTree(c, it, layoutRels, pkg, theme, placeholders, decorativeOnly = true) }
                layout?.documentElement?.child("cSld")?.child("spTree")?.let { renderSpTree(c, it, rels, pkg, theme, placeholders, decorativeOnly = true) }
                slide.documentElement.child("cSld")?.child("spTree")?.let { renderSpTree(c, it, rels, pkg, theme, placeholders) }
                val jpg = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, jpg)
                out[index] = jpg.toByteArray()
            } catch (ex: Exception) {
                bad[index] = ex.message ?: ex.javaClass.simpleName
            } finally {
                bmp.recycle()
            }
        }
        return Result(Collections.unmodifiableMap(out), Collections.unmodifiableMap(bad), notes)
    }

    private fun themeOf(pkg: OoxmlPackage): Theme {
        val path = generateSequence(1) { it + 1 }.map { "ppt/theme/theme$it.xml" }.firstOrNull { pkg.has(it) }
        val doc = path?.let { pkg.xml(it) }
        val colors = HashMap<String, Int>()
        doc?.documentElement?.child("themeElements")?.child("clrScheme")?.let { scheme ->
            for (e in scheme.childElements()) {
                val value = e.child("srgbClr")?.attr("val") ?: e.child("sysClr")?.attr("lastClr")
                value?.let { colors[e.localName] = parseHex(it) }
            }
        }
        var major = "Calibri Light"; var minor = "Calibri"
        doc?.documentElement?.child("themeElements")?.child("fontScheme")?.let { fs ->
            fs.child("majorFont")?.child("latin")?.attr("typeface")?.takeIf { it.isNotBlank() }?.let { major = it }
            fs.child("minorFont")?.child("latin")?.attr("typeface")?.takeIf { it.isNotBlank() }?.let { minor = it }
        }
        val clrMap = mapOf(
            "bg1" to "lt1", "tx1" to "dk1", "bg2" to "lt2", "tx2" to "dk2",
            "accent1" to "accent1", "accent2" to "accent2", "accent3" to "accent3",
            "accent4" to "accent4", "accent5" to "accent5", "accent6" to "accent6",
            "hlink" to "hlink", "folHlink" to "folHlink"
        )
        val textStyles = HashMap<String, Map<Int, Element>>()
        val masterPath = generateSequence(1) { it + 1 }.map { "ppt/slideMasters/slideMaster$it.xml" }.firstOrNull { pkg.has(it) }
        masterPath?.let { pkg.xml(it) }?.documentElement?.child("txStyles")?.let { tx ->
            for (key in listOf("titleStyle", "bodyStyle", "otherStyle")) {
                val levels = HashMap<Int, Element>()
                tx.child(key)?.childElements()?.forEach { e ->
                    val n = Regex("lvl(\\d+)pPr").matchEntire(e.localName)?.groupValues?.get(1)?.toIntOrNull()
                    if (n != null) levels[n - 1] = e
                }
                textStyles[key] = levels
            }
        }
        return Theme(colors, major, minor, clrMap, textStyles)
    }

    private fun buildPlaceholders(layout: org.w3c.dom.Document?, master: org.w3c.dom.Document?): Map<String, Placeholder> {
        val out = HashMap<String, Placeholder>()
        for (doc in listOf(master, layout)) {
            val tree = doc?.documentElement?.child("cSld")?.child("spTree") ?: continue
            for (sp in tree.descendants("sp")) {
                val ph = sp.child("nvSpPr")?.child("nvPr")?.child("ph") ?: continue
                val type = ph.attr("type", "body")
                val idx = ph.attrInt("idx", 0)
                val rect = xfrmOf(sp) ?: continue
                out["$type:$idx"] = Placeholder(type, idx, rect)
            }
        }
        return out
    }

    private fun renderSpTree(
        c: Canvas, tree: Element, rels: Map<String, String>, pkg: OoxmlPackage, theme: Theme,
        placeholders: Map<String, Placeholder>, decorativeOnly: Boolean = false
    ) {
        for (node in tree.childElements()) {
            when (node.localName) {
                "sp" -> renderShape(c, node, rels, pkg, theme, placeholders, decorativeOnly)
                "pic" -> renderPicture(c, node, rels, pkg, theme)
                "graphicFrame" -> renderGraphicFrame(c, node, rels, pkg, theme)
                "grpSp" -> renderGroup(c, node, rels, pkg, theme, placeholders)
                "cxnSp" -> renderConnector(c, node, theme)
            }
        }
    }

    private fun renderGroup(c: Canvas, node: Element, rels: Map<String, String>, pkg: OoxmlPackage, theme: Theme, placeholders: Map<String, Placeholder>) {
        val xfrm = node.child("grpSpPr")?.child("xfrm") ?: return
        val off = xfrm.child("off"); val ext = xfrm.child("ext"); val chOff = xfrm.child("chOff"); val chExt = xfrm.child("ext")
        if (off == null || ext == null || chOff == null || chExt == null) return
        val g = GroupXfrm(pt(off.attrLong("x")), pt(off.attrLong("y")), pt(ext.attrLong("cx")), pt(ext.attrLong("cy")), pt(chOff.attrLong("x")), pt(chOff.attrLong("y")), pt(chExt.attrLong("cx")), pt(chExt.attrLong("cy")))
        c.save()
        c.translate(g.offX, g.offY)
        if (g.chW != 0f && g.chH != 0f) c.scale(g.extX / g.chW, g.extY / g.chH)
        c.translate(-g.chX, -g.chY)
        for (child in node.childElements()) {
            when (child.localName) {
                "sp" -> renderShape(c, child, rels, pkg, theme, placeholders)
                "pic" -> renderPicture(c, child, rels, pkg, theme)
                "graphicFrame" -> renderGraphicFrame(c, child, rels, pkg, theme)
                "grpSp" -> renderGroup(c, child, rels, pkg, theme, placeholders)
                "cxnSp" -> renderConnector(c, child, theme)
            }
        }
        c.restore()
    }

    private fun renderShape(c: Canvas, sp: Element, rels: Map<String, String>, pkg: OoxmlPackage, theme: Theme, placeholders: Map<String, Placeholder>, decorativeOnly: Boolean = false) {
        val ph = sp.child("nvSpPr")?.child("nvPr")?.child("ph")
        if (decorativeOnly && ph != null) return
        val spPr = sp.child("spPr") ?: return
        val rect = xfrmOf(sp) ?: placeholderRect(sp, placeholders) ?: return
        if (rect.width() <= 0f || rect.height() <= 0f) return
        val xfrm = spPr.child("xfrm")
        c.save()
        applyTransform(c, rect, xfrm)
        val custGeom = spPr.child("custGeom")
        val prstGeom = spPr.child("prstGeom")
        val prst = prstGeom?.attr("prst", "rect") ?: "rect"
        val adj = prstGeom?.child("avLst")?.children("gd").orEmpty().mapNotNull {
            Regex("val\\s+(-?\\d+)").find(it.attr("fmla"))?.groupValues?.get(1)?.toDoubleOrNull()
        }
        val customPaths = custGeom?.let { PptxGeometry.custom(it, rect) }
        val path = customPaths?.fill
            ?: PptxGeometry.preset(prst, rect, adj.map { (it / 100000.0).toFloat() })
        val strokePath = customPaths?.stroke ?: path
        val fill = spPr.childElements().firstOrNull { it.localName in setOf("noFill", "solidFill", "gradFill", "blipFill", "pattFill", "grpFill") }
            ?: styleFill(sp, theme)
        val line = spPr.child("ln") ?: styleLine(sp, theme)
        val filled = fill?.let { drawFill(c, it, path, rect, rels, pkg, theme) } ?: false
        line?.let { drawLine(c, it, strokePath, rect, theme) }
        if (!filled && line == null && (prst in setOf("line", "straightConnector1") || customPaths != null)) {
            c.drawPath(strokePath, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1f })
        }
        c.restore()
        sp.child("txBody")?.let { renderTextBody(c, it, rect, theme, xfrm, phType = ph?.attr("type", "body")) }
    }

    private fun renderPicture(c: Canvas, pic: Element, rels: Map<String, String>, pkg: OoxmlPackage, theme: Theme) {
        val spPr = pic.child("spPr") ?: return
        val rect = xfrmOf(pic) ?: return
        val xfrm = spPr.child("xfrm")
        val blipFill = pic.child("blipFill") ?: return
        val blip = blipFill.child("blip") ?: return
        val id = blip.attr("r:embed").ifBlank { blip.attr("embed") }
        val path = rels[id] ?: return
        val bytes = pkg.bytes(path) ?: return
        val bmp = decodeImage(bytes, path.substringAfterLast('.', ""))
        c.save()
        applyTransform(c, rect, xfrm)
        val prst = spPr.child("prstGeom")?.attr("prst", "rect") ?: "rect"
        val clip = PptxGeometry.preset(prst, rect)
        c.save(); c.clipPath(clip)
        val src = blipFill.child("srcRect")
        if (src != null) {
            val l = src.attrInt("l") / 100000f; val t = src.attrInt("t") / 100000f
            val r = src.attrInt("r") / 100000f; val b = src.attrInt("b") / 100000f
            val sx = (bmp.width * l).toInt(); val sy = (bmp.height * t).toInt()
            val sw = (bmp.width * (1 - l - r)).toInt().coerceAtLeast(1); val sh = (bmp.height * (1 - t - b)).toInt().coerceAtLeast(1)
            c.drawBitmap(bmp, android.graphics.Rect(sx, sy, sx + sw, sy + sh), rect, null)
        } else c.drawBitmap(bmp, null, rect, null)
        c.restore()
        spPr.child("ln")?.let { c.drawPath(clip, linePaint(it, theme)) }
        c.restore()
        bmp.recycle()
    }

    private fun renderGraphicFrame(c: Canvas, frame: Element, rels: Map<String, String>, pkg: OoxmlPackage, theme: Theme) {
        val rect = xfrmOf(frame) ?: return
        val graphic = frame.child("graphic") ?: return
        val data = graphic.child("graphicData") ?: return
        val uri = data.attr("uri")
        val tbl = data.child("tbl")
        if (tbl != null) { renderTable(c, tbl, rect, pkg, theme); return }
        if (uri.contains("chart")) {
            val chart = data.child("chart") ?: return
            val id = chart.attr("r:id").ifBlank { chart.attr("id") }
            val path = rels[id] ?: return
            val bytes = pkg.bytes(path) ?: return
            val bmp = ChartCanvasRenderer.render(bytes, (rect.width() * 2).toInt().coerceAtLeast(1), (rect.height() * 2).toInt().coerceAtLeast(1), theme.colors)
            c.drawBitmap(bmp, null, rect, null); bmp.recycle()
            return
        }
        if (uri.contains("diagram")) {
            val ids = data.child("relIds") ?: return
            val dm = ids.attr("r:dm").ifBlank { ids.attr("dm") }
            val lo = ids.attr("r:lo").ifBlank { ids.attr("lo") }
            val dataBytes = rels[dm]?.let { pkg.bytes(it) } ?: return
            val layoutBytes = rels[lo]?.let { pkg.bytes(it) }
            val bmp = SmartArtCanvasRenderer.render(dataBytes, layoutBytes, (rect.width() * 2).toInt().coerceAtLeast(1), (rect.height() * 2).toInt().coerceAtLeast(1), theme.colors)
            c.drawBitmap(bmp, null, rect, null); bmp.recycle()
        }
    }

    private fun renderTable(c: Canvas, tbl: Element, rect: RectF, pkg: OoxmlPackage, theme: Theme) {
        val grid = tbl.child("tblGrid")?.children("gridCol").orEmpty().map { pt(it.attrLong("w")) }
        val rows = tbl.children("tr")
        val tblPr = tbl.child("tblPr")
        val styleId = tblPr?.child("tableStyleId")?.textContent?.trim().orEmpty()
        val style = pkg.xml("ppt/tableStyles.xml")?.documentElement?.children("tblStyle")
            ?.firstOrNull { it.attr("styleId").equals(styleId, ignoreCase = true) }
        val useFirstRow = tblPr?.attr("firstRow") in setOf("1", "true", "on")
        val useBandRows = tblPr?.attr("bandRow") in setOf("1", "true", "on")
        val wholeStyle = style?.child("wholeTbl")?.child("tcStyle")
        var y = rect.top
        for ((ri, row) in rows.withIndex()) {
            val h = pt(row.attrLong("h", 457200))
            val rowStyleName = when {
                ri == 0 && useFirstRow -> "firstRow"
                useBandRows -> if ((ri - if (useFirstRow) 1 else 0) % 2 == 0) "band1H" else "band2H"
                else -> "wholeTbl"
            }
            val rowStyle = style?.child(rowStyleName)?.child("tcStyle")
            val rowTxStyle = style?.child(rowStyleName)?.child("tcTxStyle")
                ?: style?.child("wholeTbl")?.child("tcTxStyle")
            val tableTextColor = rowTxStyle?.childElements()?.firstOrNull { it.localName in COLOR_NODES }
                ?.let { colorOf(it, theme) }
            val tableBold = rowTxStyle?.attr("b") in setOf("1", "true", "on")
            val styleFill = rowStyle?.child("fill") ?: wholeStyle?.child("fill")
            val styleBorder = rowStyle?.child("tcBdr")?.childElements()?.firstOrNull { it.child("ln") != null }
                ?: wholeStyle?.child("tcBdr")?.childElements()?.firstOrNull { it.child("ln") != null }
            var x = rect.left
            var col = 0
            var pending = 0
            for (cell in row.children("tc")) {
                if (pending > 0) { pending--; col++; continue }
                val span = cell.attrInt("gridSpan", 1).coerceAtLeast(1)
                val w = (col until minOf(col + span, grid.size)).sumOf { grid[it].toDouble() }.toFloat()
                val cellRect = RectF(x, y, x + w, y + h)
                val explicitFill = cell.child("tcPr")?.childElements()?.firstOrNull {
                    it.localName in setOf("solidFill", "noFill", "gradFill", "blipFill", "pattFill")
                }
                val fill = explicitFill ?: styleFill
                val fillColor = when (fill?.localName) {
                    "solidFill" -> colorOf(fill, theme)
                    "fill" -> fill.child("solidFill")?.let { colorOf(it, theme) } ?: Color.WHITE
                    "noFill" -> Color.WHITE
                    else -> Color.WHITE
                }
                c.drawRect(cellRect, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor })
                val line = styleBorder?.child("ln")
                val border = if (line != null) linePaint(line, theme) else Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(60, 60, 60); this.style = Paint.Style.STROKE; strokeWidth = 1.5f
                }
                c.drawRect(cellRect, border)
                cell.child("txBody")?.let {
                    renderTextBody(c, it, RectF(cellRect.left + 4f, cellRect.top + 2f, cellRect.right - 4f, cellRect.bottom - 2f),
                        theme, defaultSize = 14f, tableColor = tableTextColor, tableBold = tableBold)
                }
                x += w
                col += span
                pending = span - 1
            }
            y += h
        }
    }

    private fun renderConnector(c: Canvas, node: Element, theme: Theme) {
        val spPr = node.child("spPr") ?: return
        val rect = xfrmOf(node) ?: return
        c.save()
        applyTransform(c, rect, spPr.child("xfrm"))
        val path = spPr.child("custGeom")?.let { PptxGeometry.custom(it, rect)?.stroke }
            ?: connectorPath(spPr.child("prstGeom")?.attr("prst", "line") ?: "line", rect)
        (spPr.child("ln") ?: styleLine(node, theme))?.let { ln ->
            val paint = linePaint(ln, theme)
            // 连接器自己有 <a:ln> 但没写颜色时，颜色仍应继承 <p:style><a:lnRef>，否则画成黑色。
            if (ln.child("solidFill") == null && ln.childElements().none { it.localName in COLOR_NODES }) {
                styleLine(node, theme)?.childElements()?.firstOrNull { it.localName in COLOR_NODES }
                    ?.let { paint.color = colorOf(it, theme) }
            }
            c.drawPath(path, paint)
            val measure = android.graphics.PathMeasure(path, false)
            val length = measure.length
            if (length > 0f) {
                val point = FloatArray(2)
                val tangent = FloatArray(2)
                if (measure.getPosTan(0f, point, tangent)) {
                    drawConnectorEnd(c, ln.child("headEnd"), point[0], point[1], -tangent[0], -tangent[1], paint)
                }
                if (measure.getPosTan(length, point, tangent)) {
                    drawConnectorEnd(c, ln.child("tailEnd"), point[0], point[1], tangent[0], tangent[1], paint)
                }
            }
        }
        c.restore()
    }

    private fun connectorPath(prst: String, r: RectF): Path = Path().apply {
        when (prst) {
            "bentConnector3" -> {
                val midX = r.centerX()
                moveTo(r.left, r.top)
                lineTo(midX, r.top)
                lineTo(midX, r.bottom)
                lineTo(r.right, r.bottom)
            }
            else -> when {
                r.width() <= 0.5f -> { moveTo(r.centerX(), r.top); lineTo(r.centerX(), r.bottom) }
                r.height() <= 0.5f -> { moveTo(r.left, r.centerY()); lineTo(r.right, r.centerY()) }
                else -> { moveTo(r.left, r.top); lineTo(r.right, r.bottom) }
            }
        }
    }

    private fun drawConnectorEnd(c: Canvas, end: Element?, x: Float, y: Float, dx: Float, dy: Float, paint: Paint) {
        val type = end?.attr("type") ?: return
        if (type == "none") return
        val length = kotlin.math.hypot(dx, dy).coerceAtLeast(0.001f)
        val ux = dx / length; val uy = dy / length
        val size = (paint.strokeWidth * 5f).coerceIn(6f, 18f)
        val half = size * 0.42f
        val bx = x - ux * size; val by = y - uy * size
        val px = -uy * half; val py = ux * half
        val marker = Path().apply {
            when (type) {
                "oval" -> addOval(RectF(bx - half, by - half, bx + half, by + half), Path.Direction.CW)
                "diamond" -> {
                    moveTo(x, y); lineTo(x - ux * size * 0.5f + px, y - uy * size * 0.5f + py)
                    lineTo(bx, by); lineTo(x - ux * size * 0.5f - px, y - uy * size * 0.5f - py); close()
                }
                else -> {
                    moveTo(x, y)
                    if (type == "stealth") lineTo(bx + px * 0.45f, by + py * 0.45f) else lineTo(bx + px, by + py)
                    lineTo(bx, by)
                    if (type == "stealth") lineTo(bx - px * 0.45f, by - py * 0.45f) else lineTo(bx - px, by - py)
                    close()
                }
            }
        }
        val filled = type in setOf("triangle", "stealth", "diamond", "oval", "arrow")
        c.drawPath(marker, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = paint.color
            style = if (filled) Paint.Style.FILL else Paint.Style.STROKE
            strokeWidth = paint.strokeWidth.coerceAtLeast(1f)
        })
    }

    private fun renderTextBody(
        c: Canvas, txBody: Element, rect: RectF, theme: Theme, xfrm: Element? = null,
        defaultSize: Float = 18f, phType: String? = null,
        tableColor: Int? = null, tableBold: Boolean = false
    ) {
        val bodyPr = txBody.child("bodyPr")
        val l = pt(bodyPr?.attrLong("l", 91440) ?: 91440)
        val t = pt(bodyPr?.attrLong("t", 45720) ?: 45720)
        val r = pt(bodyPr?.attrLong("r", 91440) ?: 91440)
        val b = pt(bodyPr?.attrLong("b", 45720) ?: 45720)
        val box = RectF(rect.left + l, rect.top + t, rect.right - r, rect.bottom - b)
        if (box.width() <= 1f || box.height() <= 1f) return
        val anchor = bodyPr?.attr("anchor", "t") ?: "t"
        val wrapNone = bodyPr?.attr("wrap") == "none"
        // 只有明确声明“溢出时缩小文字”的 normAutofit 文本框才允许缩字；不换行/不自动缩放/自动调整形状的文本框保持原始字号，超出部分照 WPS 一样溢出显示
        val allowShrink = !wrapNone && bodyPr?.child("normAutofit") != null
        var scale = 1f
        var built = buildTextLayouts(txBody, box.width(), theme, defaultSize, scale, phType, tableColor, tableBold, wrapNone)
        var attempts = 0
        while (allowShrink && built.second > box.height() && attempts++ < 6) {
            scale *= (box.height() / built.second * 0.98f).coerceAtLeast(0.5f)
            built = buildTextLayouts(txBody, box.width(), theme, defaultSize, scale, phType, tableColor, tableBold, wrapNone)
        }
        // 标题占位符字体度量比 PowerPoint 略宽时只微调 1%~8% 保持单行，避免像正文一样被大幅缩小或折成两行
        if (phType == "title" || phType == "ctrTitle") {
            var titleTries = 0
            while (built.first.size == 1 && built.first[0].layout.lineCount > 1 && attempts == 0 && titleTries++ < 3 && scale > 0.9f) {
                val firstLineWidth = (0 until built.first[0].layout.lineCount).maxOf { built.first[0].layout.getLineWidth(it) }.coerceAtLeast(1f)
                scale *= (box.width() / firstLineWidth).coerceIn(0.92f, 0.99f)
                built = buildTextLayouts(txBody, box.width(), theme, defaultSize, scale, phType, tableColor, tableBold, wrapNone)
            }
        }
        val (layouts, total) = built
        val y = when (anchor) { "ctr" -> box.top + (box.height() - total) / 2f; "b" -> box.bottom - total; else -> box.top }
        c.save()
        // 横向按文本框裁切（自动换行时避免长单词横向溢出）；纵向不裁切，避免紧贴字高的文本框把上下笔画切掉
        if (!wrapNone) c.clipRect(box.left - 0.5f, -100000f, box.right + 0.5f, 100000f)
        if (xfrm != null) applyTransform(c, rect, xfrm)
        var cy = y
        for (item in layouts) {
            c.save(); c.translate(box.left, cy); item.layout.draw(c); c.restore()
            if (item.bullet != null) {
                val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = item.bulletSize; color = item.bulletColor }
                c.drawText(item.bullet, box.left + item.bulletX, cy + item.layout.getLineBaseline(0), p)
            }
            cy += item.layout.height
        }
        c.restore()
    }

    private data class TextItem(val layout: StaticLayout, val bullet: String?, val bulletX: Float, val bulletSize: Float, val bulletColor: Int)

    private fun buildTextLayouts(
        txBody: Element, width: Float, theme: Theme, defaultSize: Float, scale: Float, phType: String?,
        tableColor: Int? = null, tableBold: Boolean = false, wrapNone: Boolean = false
    ): Pair<List<TextItem>, Float> {
        val out = ArrayList<TextItem>()
        var total = 0f
        val styleKey = when (phType) {
            "title", "ctrTitle" -> "titleStyle"
            "body", "obj" -> "bodyStyle"
            else -> "otherStyle"
        }
        for (p in txBody.children("p")) {
            val pPr = p.child("pPr")
            val lvl = pPr?.attrInt("lvl", 0) ?: 0
            val style = txBody.child("lstStyle")?.children("lvl${lvl + 1}pPr")?.firstOrNull()
                ?: theme.textStyles[styleKey]?.get(lvl)
            val defRPr = style?.child("defRPr")
            val paraSize = defRPr?.attrInt("sz", (defaultSize * 100).toInt())?.div(100f) ?: defaultSize
            val marL = pt(pPr?.attrLong("marL", style?.attrLong("marL", 0) ?: 0) ?: 0)
            val indent = pt(pPr?.attrLong("indent", style?.attrLong("indent", 0) ?: 0) ?: 0)
            val noBullet = pPr?.child("buNone") != null || (pPr?.child("buChar") == null && pPr?.child("buAutoNum") == null && style?.child("buNone") != null)
            val bullet = when {
                noBullet -> null
                pPr?.child("buChar") != null -> pPr.child("buChar")?.attr("char")
                pPr?.child("buAutoNum") != null -> "•"
                else -> style?.child("buChar")?.attr("char")
            }
            val bulletGap = if (bullet != null) paraSize * 0.8f * scale else 0f
            val ss = SpannableStringBuilder()
            for (node in p.childElements()) {
                when (node.localName) {
                    "r" -> {
                        val rPr = node.child("rPr") ?: defRPr
                        val start = ss.length
                        ss.append(node.child("t")?.textContent.orEmpty())
                        styleRun(ss, start, ss.length, rPr, theme, paraSize, scale, tableColor, tableBold)
                    }
                    "br" -> ss.append("\n")
                    "fld" -> {
                        val start = ss.length
                        ss.append(node.child("t")?.textContent.orEmpty())
                        styleRun(ss, start, ss.length, node.child("rPr") ?: defRPr, theme, paraSize, scale, tableColor, tableBold)
                    }
                }
            }
            if (ss.isEmpty()) ss.append(" ")
            val firstIndent = (marL + bulletGap + indent).toInt().coerceAtLeast(0)
            val restIndent = (marL + bulletGap).toInt().coerceAtLeast(0)
            ss.setSpan(IndentSpan(firstIndent, restIndent), 0, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            val algn = pPr?.attr("algn")?.ifBlank { style?.attr("algn").orEmpty() } ?: style?.attr("algn").orEmpty()
            val align = when (algn) { "ctr" -> Layout.Alignment.ALIGN_CENTER; "r" -> Layout.Alignment.ALIGN_OPPOSITE; else -> Layout.Alignment.ALIGN_NORMAL }
            val lineSpacing = pPr?.child("lnSpc")?.child("spcPct")?.attr("val")?.toIntOrNull()
                ?: style?.child("lnSpc")?.child("spcPct")?.attr("val")?.toIntOrNull()
            val spacing = lineSpacing?.let { maxOf(it, 100000) / 100000f } ?: 1.0f
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { isSubpixelText = true }
            var layoutWidth = width
            if (wrapNone) {
                // wrap="none"：文本框宽度随文字自动伸展，不得折行
                val probe = StaticLayout.Builder.obtain(ss, 0, ss.length, paint, 1_000_000)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build()
                val natural = (0 until probe.lineCount).maxOfOrNull { probe.getLineWidth(it) } ?: 0f
                layoutWidth = maxOf(width, natural + 2f)
            }
            val layout = StaticLayout.Builder.obtain(ss, 0, ss.length, paint, layoutWidth.toInt().coerceAtLeast(1))
                .setAlignment(align).setLineSpacing(0f, spacing).setIncludePad(false).build()
            val size = paraSize * scale
            val bulletColor = defRPr?.child("solidFill")?.let { colorOf(it, theme) } ?: Color.BLACK
            out.add(TextItem(layout, bullet, marL, size * 0.55f, bulletColor))
            total += layout.height
        }
        return out to total
    }

    private fun styleRun(
        ss: SpannableStringBuilder, start: Int, end: Int, rPr: Element?, theme: Theme,
        defaultSize: Float, scale: Float, tableColor: Int? = null, tableBold: Boolean = false
    ) {
        if (end <= start) return
        val size = (rPr?.attrInt("sz", (defaultSize * 100).toInt()) ?: (defaultSize * 100).toInt()) / 100f * scale
        ss.setSpan(AbsoluteSizeSpan(size.toInt().coerceAtLeast(1), true), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        val explicitBold = rPr?.attr("b")
        val bold = when (explicitBold) {
            "1", "true" -> true
            "0", "false" -> false
            else -> tableBold
        }
        val italic = rPr?.attr("i") in setOf("1", "true")
        if (bold || italic) ss.setSpan(StyleSpan((if (bold) Typeface.BOLD else 0) or (if (italic) Typeface.ITALIC else 0)), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        val explicitColor = rPr?.child("solidFill")?.let { colorOf(it, theme) }
        (explicitColor ?: tableColor)?.let { ss.setSpan(ForegroundColorSpan(it), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE) }
        val font = rPr?.child("latin")?.attr("typeface")?.replace("+mj-lt", theme.majorFont)?.replace("+mn-lt", theme.minorFont)
        if (!font.isNullOrBlank()) ss.setSpan(TypefaceSpan(font), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun drawFill(c: Canvas, fill: Element, path: Path, rect: RectF, rels: Map<String, String>, pkg: OoxmlPackage, theme: Theme): Boolean {
        return when (fill.localName) {
            "noFill" -> false
            "solidFill", "fillRef" -> { c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colorOf(fill, theme) }); true }
            "gradFill" -> {
                val stops = fill.child("gsLst")?.children("gs").orEmpty()
                val colors = stops.map { colorOf(it, theme) }.toIntArray()
                if (colors.size >= 2) {
                    val shader = LinearGradient(rect.left, rect.top, rect.right, rect.bottom, colors, null, Shader.TileMode.CLAMP)
                    c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader })
                }
                true
            }
            "blipFill" -> {
                val blip = fill.child("blip") ?: return false
                val id = blip.attr("r:embed").ifBlank { blip.attr("embed") }
                val p = rels[id] ?: return false
                val bytes = pkg.bytes(p) ?: return false
                val bmp = decodeImage(bytes, p.substringAfterLast('.', ""))
                c.save(); c.clipPath(path); c.drawBitmap(bmp, null, rect, null); c.restore(); bmp.recycle(); true
            }
            else -> false
        }
    }

    private fun drawLine(c: Canvas, ln: Element, path: Path, rect: RectF, theme: Theme) {
        if (ln.child("noFill") != null) return
        val paint = linePaint(ln, theme)
        c.drawPath(path, paint)
        val head = ln.child("headEnd"); val tail = ln.child("tailEnd")
        if (head?.attr("type") in setOf("triangle", "stealth", "arrow")) arrowAt(c, rect.left, rect.centerY(), rect.right, rect.centerY(), paint.color, true)
        if (tail?.attr("type") in setOf("triangle", "stealth", "arrow")) arrowAt(c, rect.right, rect.centerY(), rect.left, rect.centerY(), paint.color, false)
    }

    private fun linePaint(ln: Element, theme: Theme): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = pt(ln.attrLong("w", 12700)).coerceAtLeast(0.5f)
        // lnRef 里也可能是直接放颜色（和 fillRef 一样），不只包 solidFill。
        color = (ln.child("solidFill") ?: ln.childElements().firstOrNull { it.localName in COLOR_NODES })
            ?.let { colorOf(it, theme) } ?: Color.BLACK
        when (ln.child("prstDash")?.attr("val")) {
            "dash" -> pathEffect = android.graphics.DashPathEffect(floatArrayOf(6f, 4f), 0f)
            "dot" -> pathEffect = android.graphics.DashPathEffect(floatArrayOf(1f, 3f), 0f)
        }
    }

    private fun arrowAt(c: Canvas, x: Float, y: Float, fx: Float, fy: Float, color: Int, head: Boolean) {
        val ang = atan2(y - fy, x - fx)
        val size = 6f
        val p = Path().apply {
            moveTo(x, y)
            lineTo(x - cos(ang) * size + sin(ang) * size * 0.5f, y - sin(ang) * size - cos(ang) * size * 0.5f)
            lineTo(x - cos(ang) * size - sin(ang) * size * 0.5f, y - sin(ang) * size + cos(ang) * size * 0.5f)
            close()
        }
        c.drawPath(p, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color })
    }

    private fun styleFill(sp: Element, theme: Theme): Element? {
        val ref = sp.child("style")?.child("fillRef") ?: return null
        if (ref.attrInt("idx", 1) == 0) return null
        // fillRef 有两种写法：包一层 solidFill/gradFill，或直接放一个颜色。
        // 实测 shapes.pptx 的三个图形全是 `<a:fillRef idx="1"><a:schemeClr val="accent1"/>`，
        // 只认 solidFill 就把整页图形判成「没填充」，白底上看着像整页空白（用户报的「第 3 页没了」）。
        val fill = ref.childElements().firstOrNull { it.localName in setOf("solidFill", "gradFill", "blipFill", "pattFill") }
        if (fill != null) return fill
        return ref.takeIf { ref.childElements().firstOrNull()?.localName in COLOR_NODES }
    }

    private fun styleLine(sp: Element, theme: Theme): Element? = sp.child("style")?.child("lnRef")

    private val COLOR_NODES = setOf("schemeClr", "srgbClr", "scrgbClr", "hslClr", "prstClr", "sysClr")

    private fun colorOf(fill: Element, theme: Theme): Int {
        // 传进来的既可能是填充元素（solidFill/gradFill 的一档、gs 里的一档），也可能本身就是一个颜色元素
        // （`fillRef`/`lnRef` 里直接写 `<a:schemeClr/>`，实测 shapes.pptx 就是这样）。
        val color = if (fill.localName in COLOR_NODES) fill else fill.childElements().firstOrNull() ?: return Color.BLACK
        val base = when (color.localName) {
            "srgbClr" -> parseHex(color.attr("val"))
            "sysClr" -> parseHex(color.attr("lastClr", "000000"))
            "schemeClr" -> {
                val key = color.attr("val")
                val mapped = theme.clrMap[key] ?: key
                theme.colors[mapped] ?: when (key) { "bg1", "lt1" -> Color.WHITE; "tx1", "dk1" -> Color.BLACK; else -> Color.BLACK }
            }
            else -> Color.BLACK
        }
        return applyMods(base, color)
    }

    /**
     * ECMA-376 的颜色变换子元素（tint/shade/lumMod/lumOff/alpha）。
     * 之前这里一个都不认：shapes.pptx 表头写的是 `accent1 + lumMod 20000 + lumOff 80000`（浅蓝），
     * 不认就画成正蓝底配黑字，比网页版还差。lumMod/lumOff 按 HSL 的明度算（规范口径），
     * tint/shade 按 RGB 线性，alpha 直接改透明通道。
     */
    internal fun applyMods(argb: Int, color: Element): Int {
        var lumMod = 100000; var lumOff = 0; var tint = 0; var shade = 100000; var alpha = 100000
        var seen = false
        for (m in color.childElements()) {
            val v = m.attr("val").toIntOrNull() ?: continue
            when (m.localName) {
                "lumMod" -> { lumMod = v; seen = true }
                "lumOff" -> { lumOff = v; seen = true }
                "tint" -> { tint = v; seen = true }
                "shade" -> { shade = v; seen = true }
                "alpha" -> { alpha = v; seen = true }
            }
        }
        if (!seen) return argb
        var rgb = argb and 0xFFFFFF
        if (lumMod != 100000 || lumOff != 0) rgb = adjustLuminance(rgb, lumMod / 100000.0, lumOff / 100000.0)
        if (tint != 0) rgb = mix(rgb, 0xFFFFFF, 1.0 - tint / 100000.0)
        if (shade != 100000) rgb = mix(rgb, 0x000000, 1.0 - shade / 100000.0)
        return ((alpha.coerceIn(0, 100000) * 255 / 100000) shl 24) or (rgb and 0xFFFFFF)
    }

    /** 与目标色按 [f] 线性混合（tint 混白、shade 混黑共用）。 */
    private fun mix(rgb: Int, target: Int, f: Double): Int {
        val t = f.coerceIn(0.0, 1.0)
        fun ch(i: Int) = ((rgb shr i and 0xFF) * (1 - t) + (target shr i and 0xFF) * t).roundToInt().coerceIn(0, 255)
        return (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** HSL 明度变换：L' = clamp(L·mod + off)，色相/饱和度不动（PowerPoint 的 lumMod/lumOff 就是这个口径）。 */
    private fun adjustLuminance(rgb: Int, mod: Double, off: Double): Int {
        val r = (rgb shr 16 and 0xFF) / 255.0
        val g = (rgb shr 8 and 0xFF) / 255.0
        val b = (rgb and 0xFF) / 255.0
        val mx = maxOf(r, g, b); val mn = minOf(r, g, b); val d = mx - mn
        val l = ((mx + mn) / 2.0 * mod + off).coerceIn(0.0, 1.0)
        if (d == 0.0) { val c = (l * 255).roundToInt(); return (c shl 16) or (c shl 8) or c }
        val lum0 = (mx + mn) / 2.0
        val s = if (lum0 <= 0.5) d / (mx + mn) else d / (2 - mx - mn)
        val h = when (mx) {
            r -> ((g - b) / d + (if (g < b) 6 else 0)) / 6
            g -> ((b - r) / d + 2) / 6
            else -> ((r - g) / d + 4) / 6
        }
        val q = if (l < 0.5) l * (1 + s) else l + s - l * s
        val p = 2 * l - q
        fun ch(t: Double): Int {
            var x = t
            if (x < 0) x += 1.0
            if (x > 1) x -= 1.0
            val y = when {
                x < 1 / 6.0 -> p + (q - p) * 6 * x
                x < 1 / 2.0 -> q
                x < 2 / 3.0 -> p + (q - p) * (2 / 3.0 - x) * 6
                else -> p
            }
            return (y * 255).roundToInt().coerceIn(0, 255)
        }
        return (ch(h + 1 / 3.0) shl 16) or (ch(h) shl 8) or ch(h - 1 / 3.0)
    }

    private fun drawBackground(c: Canvas, slide: org.w3c.dom.Document, layout: org.w3c.dom.Document?, master: org.w3c.dom.Document?, pkg: OoxmlPackage, slideRels: Map<String, String>, layoutRels: Map<String, String>, theme: Theme, rect: RectF) {
        for (doc in listOf(slide, layout, master)) {
            val bg = doc?.documentElement?.child("cSld")?.child("bg") ?: continue
            val bgPr = bg.child("bgPr") ?: continue
            val fill = bgPr.childElements().firstOrNull { it.localName in setOf("noFill", "solidFill", "gradFill", "blipFill", "pattFill") }
            if (fill != null) {
                val path = Path().apply { addRect(rect, Path.Direction.CW) }
                drawFill(c, fill, path, rect, slideRels, pkg, theme)
                return
            }
        }
    }

    private fun xfrmOf(el: Element): RectF? {
        val xfrm = when (el.localName) {
            "sp", "pic", "cxnSp" -> el.child("spPr")?.child("xfrm")
            "graphicFrame" -> el.child("xfrm")
            else -> el.child("spPr")?.child("xfrm")
        } ?: return null
        val off = xfrm.child("off") ?: return null
        val ext = xfrm.child("ext") ?: return null
        val x = pt(off.attrLong("x")); val y = pt(off.attrLong("y"))
        val w = pt(ext.attrLong("cx")); val h = pt(ext.attrLong("cy"))
        return RectF(x, y, x + w, y + h)
    }

    private fun placeholderRect(sp: Element, map: Map<String, Placeholder>): RectF? {
        val ph = sp.child("nvSpPr")?.child("nvPr")?.child("ph") ?: return null
        return map["${ph.attr("type", "body")}:${ph.attrInt("idx", 0)}"]?.rect
    }

    private fun applyTransform(c: Canvas, rect: RectF, xfrm: Element?) {
        if (xfrm == null) return
        val rot = xfrm.attrLong("rot") / 60000f
        val flipH = xfrm.attr("flipH") == "1"; val flipV = xfrm.attr("flipV") == "1"
        if (rot == 0f && !flipH && !flipV) return
        val cx = rect.centerX(); val cy = rect.centerY()
        c.translate(cx, cy)
        if (rot != 0f) c.rotate(rot)
        if (flipH) c.scale(-1f, 1f)
        if (flipV) c.scale(1f, -1f)
        c.translate(-cx, -cy)
    }

    private fun decodeImage(bytes: ByteArray, ext: String): Bitmap {
        if (ext.equals("wmf", true) || ext.equals("emf", true)) return decodeVector(bytes, ext.equals("wmf", true))
        if (ext.equals("svg", true)) {
            val svg = SVG.getFromString(SvgSanitizer.sanitize(String(bytes, Charsets.UTF_8)))
            val vb = svg.documentViewBox
            val w = if (svg.documentWidth > 0f) svg.documentWidth else vb?.width() ?: 640f
            val h = if (svg.documentHeight > 0f) svg.documentHeight else vb?.height() ?: 480f
            val scale = minOf(1600f / w.coerceAtLeast(1f), 1600f / h.coerceAtLeast(1f))
            val bmp = Bitmap.createBitmap((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            svg.renderToCanvas(Canvas(bmp)); return bmp
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("PPTX 图片解码失败")
    }

    private fun decodeVector(bytes: ByteArray, wmf: Boolean): Bitmap {
        data class VecText(val x: Double, val y: Double, val size: Double, val color: Int, val text: String, val baseline: Boolean)
        data class VecOut(val svg: String, val texts: List<VecText>, val box: DoubleArray?)
        val out: VecOut = if (wmf) {
            val w = WmfSvg.svg(bytes) ?: error("PPTX WMF 解析失败")
            VecOut(w.svg, w.texts.map { VecText(it.x, it.y, it.size, it.color, it.text, false) }, w.box)
        } else {
            val e = EmfSvg.svg(bytes, includeText = false) ?: error("PPTX EMF 解析失败")
            VecOut(e.svg, e.texts.map { VecText(it.x, it.y, it.size, it.color, it.text, true) }, null)
        }
        val clean = SvgSanitizer.sanitize(out.svg)
        val svg = SVG.getFromString(clean)
        val vb = out.box ?: Regex("viewBox=\"([-0-9.]+) ([-0-9.]+) ([-0-9.]+) ([-0-9.]+)\"")
            .find(clean)?.groupValues?.drop(1)?.map { it.toDouble() }?.toDoubleArray()
        val box = vb ?: doubleArrayOf(0.0, 0.0, 640.0, 480.0)
        val scale = minOf(1600.0 / box[2].coerceAtLeast(1.0), 1600.0 / box[3].coerceAtLeast(1.0))
        val bmp = Bitmap.createBitmap((box[2] * scale).toInt().coerceAtLeast(1), (box[3] * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        svg.renderToCanvas(Canvas(bmp))
        val c = Canvas(bmp)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT }
        for (t in out.texts) {
            paint.textSize = (t.size * scale * 0.9).toFloat().coerceAtLeast(1f)
            paint.color = if (wmf) colorRefArgb(t.color) else t.color or 0xFF000000.toInt()
            val baseline = if (t.baseline) 0f else -paint.fontMetricsInt.ascent.toFloat()
            c.drawText(t.text, ((t.x - box[0]) * scale).toFloat(), ((t.y - box[1]) * scale).toFloat() + baseline, paint)
        }
        return bmp
    }

    private fun colorRefArgb(color: Int): Int {
        val r = color and 0xFF
        val g = (color ushr 8) and 0xFF
        val b = (color ushr 16) and 0xFF
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun pt(emu: Long): Float = emu / 12700f
    private fun parseHex(value: String): Int = value.toLongOrNull(16)?.let { (it or 0xFF000000).toInt() } ?: Color.BLACK
}
