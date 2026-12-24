package com.example.myai.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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
import android.text.style.LineHeightSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import org.w3c.dom.Element
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Collections
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

object DocxCanvasRenderer {

    private const val TWIP_TO_PT = 0.05f
    private const val EMU_PER_PT = 12700f
    private const val RENDER_PX_PER_PT = 3.2f

    data class PageSetup(
        val width: Float = 595f,
        val height: Float = 842f,
        val left: Float = 48f,
        val right: Float = 48f,
        val top: Float = 48f,
        val bottom: Float = 48f,
        val gutter: Float = 0f
    ) {
        val contentWidth: Float get() = (width - left - right - gutter).coerceAtLeast(1f)
        val contentHeight: Float get() = (height - top - bottom).coerceAtLeast(1f)
    }

    data class Parsed(val paragraphs: List<DocBinary.Para>, val notes: List<String>, val page: PageSetup)

    internal sealed class DocumentBlock {
        data class Paragraph(val para: DocBinary.Para) : DocumentBlock()
        data class Table(val table: DocxTableRenderer.PreparedTable) : DocumentBlock()
    }

    internal data class DocumentSection(
        val page: PageSetup,
        val breakType: String,
        val blocks: List<DocumentBlock>,
        val headerDefault: List<DocBinary.Para> = emptyList(),
        val headerFirst: List<DocBinary.Para> = emptyList(),
        val headerEven: List<DocBinary.Para> = emptyList(),
        val footerDefault: List<DocBinary.Para> = emptyList(),
        val footerFirst: List<DocBinary.Para> = emptyList(),
        val footerEven: List<DocBinary.Para> = emptyList(),
        val headerDistance: Float = 42.5f,
        val footerDistance: Float = 49.6f,
        val titlePage: Boolean = false,
        val evenAndOdd: Boolean = false,
        val pageStart: Int? = null
    )

    internal data class DocumentModel(
        val sections: List<DocumentSection>,
        val notes: List<String>
    )

    internal class Numbering(pkg: OoxmlPackage) {
        private data class Level(val start: Int, val fmt: String, val text: String, val font: String?)
        private val nums = HashMap<String, String>()
        private val abstracts = HashMap<String, Map<Int, Level>>()

        init {
            val doc = pkg.xml("word/numbering.xml")
            if (doc != null) {
                for (n in doc.documentElement.children("num")) {
                    val id = n.attr("numId")
                    val abs = n.child("abstractNumId")?.attr("val").orEmpty()
                    if (id.isNotEmpty() && abs.isNotEmpty()) nums[id] = abs
                }
                for (a in doc.documentElement.children("abstractNum")) {
                    val id = a.attr("abstractNumId")
                    val levels = HashMap<Int, Level>()
                    for (lvl in a.children("lvl")) {
                        val ilvl = lvl.attrInt("ilvl")
                        val start = lvl.child("start")?.attrInt("val", 1) ?: 1
                        val fmt = lvl.child("numFmt")?.attr("val").orEmpty()
                        val text = lvl.child("lvlText")?.attr("val").orEmpty()
                        val font = lvl.child("rPr")?.child("rFonts")?.attr("ascii")
                        levels[ilvl] = Level(start, fmt, text, font)
                    }
                    if (id.isNotEmpty()) abstracts[id] = levels
                }
            }
        }

        fun prefix(numId: String, ilvl: Int, counters: MutableMap<String, IntArray>): String? {
            val absId = nums[numId] ?: return null
            val level = abstracts[absId]?.get(ilvl) ?: return null
            val counts = counters.getOrPut(numId) { IntArray(9) }
            if (counts[ilvl] == 0) counts[ilvl] = level.start else counts[ilvl]++
            for (i in ilvl + 1 until counts.size) counts[i] = 0
            if (level.fmt == "bullet") return bulletGlyph(level.text, level.font)
            return Regex("%(\\d+)").replace(level.text) { m ->
                val idx = m.groupValues[1].toIntOrNull()?.minus(1) ?: return@replace ""
                if (idx in counts.indices) counts[idx].toString() else ""
            }
        }

        private fun bulletGlyph(text: String, font: String?): String {
            val ch = text.firstOrNull() ?: return "•"
            return when {
                font?.contains("wingdings", true) == true -> when (ch.code) {
                    0x6E, 0xA0 -> "▪"
                    0x6C, 0x6D -> "●"
                    else -> text
                }
                font?.contains("symbol", true) == true -> when (ch.code) {
                    0xB7 -> "•"
                    else -> text
                }
                ch.code == 0xF0B7 -> "•"
                ch.code == 0xF0A7 -> "▪"
                else -> text
            }
        }
    }

    fun parse(bytes: ByteArray): Parsed {
        val model = parseDocument(bytes)
        val out = ArrayList<DocBinary.Para>()
        for (section in model.sections) {
            for (block in section.blocks) {
                when (block) {
                    is DocumentBlock.Paragraph -> {
                        out.add(block.para)
                        for (tb in block.para.textBoxes) out.addAll(tb.paragraphs)
                    }
                    is DocumentBlock.Table -> {
                        val maxHeight = (section.page.contentHeight - 4f).coerceAtLeast(1f)
                        DocxTableRenderer.renderEach(block.table, maxHeight) { image ->
                            out.add(DocBinary.Para(
                                listOf(DocBinary.Span(
                                    "",
                                    imageMaxHeight = image.heightPt.toDouble(),
                                    imageBitmap = image.bitmap,
                                    imageWidth = image.widthPt
                                )),
                                1, 0, 0, 0, 80, 0, false, false
                            ))
                            true
                        }
                    }
                }
            }
        }
        return Parsed(out, model.notes, model.sections.lastOrNull()?.page ?: PageSetup())
    }

    fun render(bytes: ByteArray, maxPages: Int, longEdge: Int = 1802): DocCanvasRenderer.Result {
        val model = parseDocument(bytes)
        return StreamingRenderer(model, maxPages, longEdge).render()
    }

    internal fun parseDocument(bytes: ByteArray): DocumentModel {
        val pkg = OoxmlPackage.open(bytes)
        val doc = pkg.xml("word/document.xml") ?: error("缺少 word/document.xml")
        val body = doc.documentElement.child("body") ?: error("DOCX 缺少 body")
        val rels = pkg.relationships("word/document.xml")
        val bodySect = body.child("sectPr")
        val nodes = body.childElements()
        val sectionEnds = nodes.indices.filter { index ->
            val node = nodes[index]
            node.localName == "p" && node.child("pPr")?.child("sectPr") != null
        }
        val numbering = Numbering(pkg)
        val counters = HashMap<String, IntArray>()
        val notes = ArrayList<String>()
        val styles = DocxStyleSheet.parse(pkg)
        val evenAndOdd = pkg.xml("word/settings.xml")?.documentElement?.child("evenAndOddHeaders")
            ?.let { onOffElement(it) } ?: false
        val sections = ArrayList<DocumentSection>()
        val hfCache = HashMap<String, List<DocBinary.Para>>()

        fun parseHfPart(path: String): List<DocBinary.Para> {
            hfCache[path]?.let { return it }
            val partDoc = pkg.xml(path) ?: return emptyList()
            val partRels = runCatching { pkg.relationships(path) }.getOrDefault(emptyMap())
            val hfCounters = HashMap<String, IntArray>()
            val list = ArrayList<DocBinary.Para>()
            fun collect(el: Element) {
                for (child in el.childElements()) {
                    when (child.localName) {
                        "p" -> list.addAll(parseParagraph(
                            child, partRels, pkg, numbering, hfCounters, notes, false,
                            styles, 0f, true
                        ))
                        "sdt" -> child.child("sdtContent")?.let { collect(it) }
                        "tbl" -> Unit
                    }
                }
            }
            collect(partDoc.documentElement)
            val result = if (list.all { it.spans.all { s -> s.text.isBlank() && s.image == null && s.imageBitmap == null } }) {
                emptyList()
            } else list
            hfCache[path] = result
            return result
        }

        fun refPath(sect: Element?, tag: String): Map<String, String> {
            val out = HashMap<String, String>()
            if (sect == null) return out
            for (ref in sect.children(tag)) {
                val type = ref.attr("type").lowercase().ifBlank { "default" }
                val id = ref.attr("r:id").ifBlank { ref.attr("id") }
                val path = rels[id]
                if (path != null) out[type] = path else out[type] = ""
            }
            return out
        }

        fun parseRange(start: Int, end: Int, page: PageSetup, gridPitchPt: Float): List<DocumentBlock> {
            val blocks = ArrayList<DocumentBlock>()
            var pageBreakNext = false
            for (index in start until end) {
                val node = nodes[index]
                when (node.localName) {
                    "p" -> {
                        val parsed = parseParagraph(
                            node, rels, pkg, numbering, counters, notes, pageBreakNext, styles, gridPitchPt
                        )
                        val isSectBreak = node.child("pPr")?.child("sectPr") != null
                        if (isSectBreak && parsed.all { it.spans.all { s -> s.text.isBlank() && s.image == null && s.imageBitmap == null } }) {
                            // 纯分节用的空段落不占正文高度，避免目录刚好占满一页时被它挤出一张空白页
                            continue
                        }
                        val markers = parsed.filter {
                            it.pageBreakBefore && it.spans.all { s -> s.text.isBlank() && s.image == null && s.imageBitmap == null }
                        }
                        blocks.addAll(parsed.filterNot { it in markers }.map { DocumentBlock.Paragraph(it) })
                        pageBreakNext = markers.isNotEmpty()
                    }
                    "tbl" -> blocks.add(DocumentBlock.Table(DocxTableRenderer.prepare(
                        node, rels, pkg, numbering, counters, notes, page.contentWidth, styles
                    )))
                    "sectPr" -> Unit
                    else -> notes.add("DOCX 含未原生绘制的正文节点 ${node.localName}")
                }
            }
            return blocks
        }

        val specs = ArrayList<Pair<Element?, IntRange>>()
        if (sectionEnds.isEmpty()) {
            specs.add(bodySect to (0 until nodes.size))
        } else {
            var start = 0
            for (endIndex in sectionEnds) {
                val sect = nodes[endIndex].child("pPr")?.child("sectPr")
                specs.add(sect to (start until (endIndex + 1)))
                start = endIndex + 1
            }
            specs.add(bodySect to (start until nodes.size))
        }
        val headerPaths = HashMap<String, String>()
        val footerPaths = HashMap<String, String>()
        for ((sect, range) in specs) {
            headerPaths.putAll(refPath(sect, "headerReference"))
            footerPaths.putAll(refPath(sect, "footerReference"))
            val page = pageSetup(sect)
            val breakType = sect?.child("type")?.attr("val")?.lowercase().orEmpty().ifBlank { "nextPage" }
            val gridPitch = sect?.child("docGrid")?.attrInt("linePitch", 0)?.let { if (it > 0) it / 20f else 0f } ?: 0f
            val pgMar = sect?.child("pgMar")
            val headerDist = (pgMar?.attrInt("header", 851) ?: 851) / 20f
            val footerDist = (pgMar?.attrInt("footer", 992) ?: 992) / 20f
            val titlePage = sect?.child("titlePg")?.let { onOffElement(it) } ?: false
            val pageStart = sect?.child("pgNumType")?.attr("start")?.toIntOrNull()
            fun hf(pathMap: Map<String, String>, type: String): List<DocBinary.Para> {
                val path = pathMap[type]?.takeIf { it.isNotBlank() } ?: return emptyList()
                return parseHfPart(path)
            }
            sections.add(DocumentSection(
                page = page,
                breakType = breakType,
                blocks = parseRange(range.first, range.last + 1, page, gridPitch),
                headerDefault = hf(headerPaths, "default"),
                headerFirst = hf(headerPaths, "first"),
                headerEven = hf(headerPaths, "even"),
                footerDefault = hf(footerPaths, "default"),
                footerFirst = hf(footerPaths, "first"),
                footerEven = hf(footerPaths, "even"),
                headerDistance = headerDist,
                footerDistance = footerDist,
                titlePage = titlePage,
                evenAndOdd = evenAndOdd,
                pageStart = pageStart
            ))
        }
        return DocumentModel(sections, notes)
    }

    private fun onOffElement(e: Element): Boolean {
        val v = e.attr("val").lowercase()
        return v != "0" && v != "false" && v != "off"
    }

    internal fun pageSetup(sectPr: Element?): PageSetup {
        val pgSz = sectPr?.child("pgSz")
        val pgMar = sectPr?.child("pgMar")
        return PageSetup(
            width = (pgSz?.attrInt("w", 11906) ?: 11906) / 20f,
            height = (pgSz?.attrInt("h", 16840) ?: 16840) / 20f,
            left = (pgMar?.attrInt("left", 1440) ?: 1440) / 20f,
            right = (pgMar?.attrInt("right", 1440) ?: 1440) / 20f,
            top = (pgMar?.attrInt("top", 1440) ?: 1440) / 20f,
            bottom = (pgMar?.attrInt("bottom", 1440) ?: 1440) / 20f,
            gutter = (pgMar?.attrInt("gutter", 0) ?: 0) / 20f
        )
    }

    internal fun parseParagraph(
        p: Element,
        rels: Map<String, String>,
        pkg: OoxmlPackage,
        numbering: Numbering,
        counters: MutableMap<String, IntArray>,
        notes: MutableList<String>,
        forcePageBreak: Boolean,
        styles: DocxStyleSheet = DocxStyleSheet.empty(),
        gridPitchPt: Float = 0f,
        dynamicPageFields: Boolean = false
    ): List<DocBinary.Para> {
        val pPr = p.child("pPr")
        val pStyleId = styles.paragraphStyleId(pPr)
        val markProps = styles.resolveMarkRPr(pStyleId, pPr)
        val props = styles.resolvePProps(pStyleId, pPr, markProps.size)
        val jc = props.jc
        val left = props.indLeft
        val first = props.indFirst
        val before = props.before
        val after = props.after
        val numId = props.numId
        val ilvl = props.ilvl
        val numbered = numbering.prefix(numId, ilvl, counters)
        val level = if (numbered != null || numId.isEmpty()) 0 else ilvl + 1
        val defaultPr = pPr?.child("rPr")
        val spans = ArrayList<DocBinary.Span>()
        if (numbered != null) {
            spans.add(DocBinary.Span(
                numbered,
                bold = markProps.bold,
                italic = markProps.italic,
                size = markProps.size,
                color = markProps.color,
                fontName = mapFontName(markProps.fontName),
                underline = markProps.underline
            ))
        }
        var pendingBreak = forcePageBreak || props.pageBreakBefore
        val out = ArrayList<DocBinary.Para>()
        val paragraphHasDrawing = p.descendants("drawing").isNotEmpty()
        val floatingBoxes = ArrayList<DocBinary.TextBox>()
        var boxesAttached = false

        data class FieldState(
            var instr: String = "",
            var dynamicToken: String? = null,
            var inResult: Boolean = false,
            var emitted: Boolean = false
        )
        val fieldStack = ArrayDeque<FieldState>()

        fun computeLineHeight(): Float {
            val visibleSpans = spans.filter { it.image == null && it.imageBitmap == null && it.text.isNotEmpty() }
            val hasVisibleText = visibleSpans.any { it.text.isNotBlank() }
            val maxSize = visibleSpans.maxOfOrNull { it.size } ?: markProps.size
            val pStyleExplicit = !pStyleId.isNullOrBlank()
            if (props.lineRule == 1) {
                val fixed = props.line / 20f
                return if (fixed > 0f) fixed else (maxSize * 1.15).toFloat()
            }
            if (props.lineRule == 2) {
                val fixed = props.line / 20f
                val single = (maxSize * 1.15).toFloat()
                return if (fixed > 0f) max(fixed, single) else single
            }
            if (dynamicPageFields && !props.snapToGrid) {
                return (maxSize * 1.15).toFloat()
            }
            val mult = if (props.line > 0) props.line / 240f else 1f
            if (props.line > 0 && pStyleExplicit && props.snapToGrid && gridPitchPt > 0f) {
                val need = maxSize.toFloat() * mult
                val lines = ceil(need / gridPitchPt - 0.001f).coerceAtLeast(1f)
                return lines * gridPitchPt
            }
            // WPS 对无样式的大字号文本（如封面 36pt 标题）按单倍行高排，避免两行标题被拉开。
            if (hasVisibleText && !pStyleExplicit && maxSize >= 28.0 && mult > 1f) {
                return (maxSize * 1.3).toFloat()
            }
            val factor = if (hasVisibleText && maxSize >= 28.0) 1.3f else 1.15f
            return (maxSize * factor * mult).toFloat()
        }

        fun flush() {
            val lineHeight = computeLineHeight()
            val boxes = if (!boxesAttached && floatingBoxes.isNotEmpty()) {
                boxesAttached = true
                ArrayList(floatingBoxes)
            } else emptyList()
            out.add(DocBinary.Para(
                ArrayList(spans), jc, left, first, before, after, level,
                false, false,
                pageBreakBefore = pendingBreak,
                lineHeightPt = lineHeight,
                defaultSize = markProps.size,
                tabs = props.tabs,
                borderBottomPt = props.borderBottom?.widthPt ?: 0f,
                borderBottomColor = props.borderBottom?.color,
                textBoxes = boxes
            ))
            spans.clear()
            pendingBreak = false
        }

        fun addText(text: String, rPr: Element?) {
            if (text.isEmpty()) return
            spans.add(makeSpan(text, rPr, pStyleId, styles))
        }

        fun handleRunChild(node: Element, rPr: Element?) {
            when (node.localName) {
                "AlternateContent" -> {
                    val pick = node.children("Choice").firstOrNull() ?: node.child("Fallback")
                    pick?.childElements()?.forEach { handleRunChild(it, rPr) }
                }
                "Choice", "Fallback" -> node.childElements().forEach { handleRunChild(it, rPr) }
                "t" -> {
                    val top = fieldStack.lastOrNull()
                    if (top != null && top.dynamicToken != null) {
                        if (top.inResult && !top.emitted) {
                            addText(top.dynamicToken!!, rPr)
                            top.emitted = true
                        }
                    } else {
                        addText(node.textContent, rPr)
                    }
                }
                "tab" -> {
                    val top = fieldStack.lastOrNull()
                    if (top == null || top.dynamicToken == null) addText("\t", rPr)
                }
                "br" -> {
                    if (node.attr("type") == "page") {
                        if (spans.isNotEmpty()) flush()
                        pendingBreak = true
                    } else addText("\n", rPr)
                }
                "cr" -> addText("\n", rPr)
                "fldChar" -> {
                    when (node.attr("fldCharType").lowercase()) {
                        "begin" -> fieldStack.addLast(FieldState())
                        "separate" -> fieldStack.lastOrNull()?.inResult = true
                        "end" -> {
                            val f = fieldStack.removeLastOrNull()
                            if (f != null && f.dynamicToken != null && !f.emitted) {
                                addText(f.dynamicToken!!, rPr)
                                f.emitted = true
                            }
                        }
                    }
                }
                "instrText" -> {
                    val f = fieldStack.lastOrNull()
                    if (f != null) {
                        f.instr += node.textContent
                        if (dynamicPageFields && f.dynamicToken == null) {
                            f.dynamicToken = pageFieldToken(f.instr)
                        }
                    }
                }
                "drawing" -> {
                    val textBox = parseTextBox(node, rels, pkg, numbering, notes, styles)
                    if (textBox != null) {
                        floatingBoxes.add(textBox)
                    } else imageSpan(node, rels, pkg, notes)?.let { spans.add(it) }
                }
                "pict" -> if (!paragraphHasDrawing) imageSpan(node, rels, pkg, notes)?.let { spans.add(it) }
                "noBreakHyphen" -> addText("-", rPr)
                "softHyphen" -> addText("\u00AD", rPr)
            }
        }

        fun readRun(r: Element, inherited: Element?) {
            val rPr = r.child("rPr") ?: inherited
            for (node in r.childElements()) handleRunChild(node, rPr)
        }

        fun readInline(node: Element) {
            when (node.localName) {
                "r" -> readRun(node, defaultPr)
                "hyperlink", "ins", "smartTag", "sdt", "sdtContent" -> {
                    for (child in node.childElements()) readInline(child)
                }
                "fldSimple" -> {
                    val token = if (dynamicPageFields) pageFieldToken(node.attr("instr")) else null
                    if (token != null) {
                        val firstRunPr = node.descendants("r").firstOrNull()?.child("rPr") ?: defaultPr
                        addText(token, firstRunPr)
                    } else {
                        for (child in node.childElements()) readInline(child)
                    }
                }
                "AlternateContent" -> {
                    val pick = node.children("Choice").firstOrNull() ?: node.child("Fallback")
                    pick?.childElements()?.forEach { readInline(it) }
                }
                "Choice", "Fallback" -> node.childElements().forEach { readInline(it) }
                else -> Unit
            }
        }

        for (node in p.childElements()) {
            if (node.localName == "pPr") continue
            readInline(node)
        }
        flush()
        return out
    }

    private fun pageFieldToken(instr: String): String? {
        val s = " " + instr.trim().uppercase().replace(Regex("\\s+"), " ") + " "
        return when {
            s.contains(" NUMPAGES ") -> "\u0002"
            s.contains(" PAGE ") -> "\u0001"
            else -> null
        }
    }

    private fun parseTextBox(
        node: Element,
        rels: Map<String, String>,
        pkg: OoxmlPackage,
        numbering: Numbering,
        notes: MutableList<String>,
        styles: DocxStyleSheet
    ): DocBinary.TextBox? {
        val txbx = node.descendants("txbxContent").firstOrNull() ?: return null
        val anchor = node.descendants("anchor").firstOrNull()
        val inline = node.descendants("inline").firstOrNull()
        val container = anchor ?: inline
        val extent = container?.child("extent") ?: node.descendants("extent").firstOrNull()
        val widthPt = (extent?.attrLong("cx", 0L) ?: 0L) / EMU_PER_PT
        val heightPt = (extent?.attrLong("cy", 0L) ?: 0L) / EMU_PER_PT
        var offsetX = 0f
        var offsetY = 0f
        if (anchor != null) {
            val hOff = anchor.child("positionH")?.child("posOffset")?.textContent?.trim()?.toLongOrNull() ?: 0L
            val vOff = anchor.child("positionV")?.child("posOffset")?.textContent?.trim()?.toLongOrNull() ?: 0L
            offsetX = hOff / EMU_PER_PT
            offsetY = vOff / EMU_PER_PT
        }
        val bodyPr = node.descendants("bodyPr").firstOrNull()
        val padLeft = (bodyPr?.attrLong("lIns", 91440L) ?: 91440L) / EMU_PER_PT
        val padRight = (bodyPr?.attrLong("rIns", 91440L) ?: 91440L) / EMU_PER_PT
        val padTop = (bodyPr?.attrLong("tIns", 45720L) ?: 45720L) / EMU_PER_PT
        val padBottom = (bodyPr?.attrLong("bIns", 45720L) ?: 45720L) / EMU_PER_PT
        val ln = node.descendants("spPr").firstOrNull()?.child("ln")
            ?: node.descendants("ln").firstOrNull()
        val borderW: Float
        val borderColor: Int?
        if (ln == null || ln.child("noFill") != null) {
            borderW = 0f
            borderColor = null
        } else {
            val emu = ln.attrLong("w", 0L)
            borderW = if (emu > 0L) emu / EMU_PER_PT else 0.75f
            borderColor = ln.descendants("srgbClr").firstOrNull()?.attr("val")
                ?.takeIf { it.length == 6 }?.let { parseColor(it, Color.BLACK) }
        }
        val inner = ArrayList<DocBinary.Para>()
        val innerCounters = HashMap<String, IntArray>()
        for (child in txbx.childElements()) {
            if (child.localName == "p") {
                inner.addAll(parseParagraph(child, rels, pkg, numbering, innerCounters, notes, false, styles, 0f, false))
            }
        }
        if (inner.isEmpty() || widthPt <= 0f || heightPt <= 0f) return null
        return DocBinary.TextBox(
            inner, offsetX, offsetY, widthPt, heightPt,
            padLeft, padRight, padTop, padBottom,
            borderW = borderW, borderColor = borderColor
        )
    }

    private fun mapFontName(name: String?): String? {
        if (name.isNullOrBlank()) return null
        val lower = name.lowercase()
        return when {
            lower.contains("黑") || lower.contains("雅黑") || lower.contains("等线") ||
                lower.contains("arial") || lower.contains("calibri") || lower.contains("helvetica") ||
                lower.contains("segoe") -> "sans-serif"
            lower.contains("宋") || lower.contains("明") || lower.contains("楷") ||
                lower.contains("仿宋") || lower.contains("times") || lower.contains("georgia") ||
                lower.contains("cambria") || lower.contains("simsun") -> "serif"
            else -> name
        }
    }

    private fun makeSpan(text: String, rPr: Element?, pStyleId: String?, styles: DocxStyleSheet): DocBinary.Span {
        val rp = styles.resolveRunRPr(pStyleId, rPr)
        return DocBinary.Span(
            text,
            bold = rp.bold,
            italic = rp.italic,
            size = rp.size,
            color = rp.color,
            fontName = mapFontName(rp.fontName),
            underline = rp.underline
        )
    }

    private fun imageSpan(node: Element, rels: Map<String, String>, pkg: OoxmlPackage, notes: MutableList<String>): DocBinary.Span? {
        val extent = drawingExtent(node)
        smartArtSpan(node, rels, pkg, extent)?.let { return it }
        val chart = node.descendants("chart").firstOrNull()
        if (chart != null) {
            val id = chart.attr("r:id").ifBlank { chart.attr("id") }
            val path = rels[id]
            val bytes = path?.let { pkg.bytes(it) }
            if (bytes != null && path != null) {
                val chartDoc = pkg.xml(path)
                val chartRoot = chartDoc?.documentElement
                val supported = chartRoot != null &&
                    chartRoot.descendants("plotArea").firstOrNull()?.childElements()?.any {
                        it.localName in setOf("barChart", "lineChart", "areaChart", "scatterChart", "pieChart", "doughnutChart")
                    } == true && chartRoot.descendants("ser").isNotEmpty()
                if (supported) {
                    val widthPx = (extent.first * RENDER_PX_PER_PT).toInt().coerceIn(320, 4096)
                    val heightPx = (extent.second * RENDER_PX_PER_PT).toInt().coerceIn(180, 4096)
                    val bmp = runCatching { ChartCanvasRenderer.render(bytes, widthPx, heightPx, themeColors(pkg)) }.getOrNull()
                    if (bmp != null) {
                        return DocBinary.Span("", imageBitmap = bmp, imageWidth = extent.first, imageMaxHeight = extent.second.toDouble())
                    }
                } else {
                    val widthPx = (extent.first * RENDER_PX_PER_PT).toInt().coerceIn(320, 4096)
                    val heightPx = (extent.second * RENDER_PX_PER_PT).toInt().coerceIn(180, 4096)
                    val bmp = runCatching { renderExtendedChart(bytes, widthPx, heightPx, themeColors(pkg)) }.getOrNull()
                    if (bmp != null) {
                        return DocBinary.Span("", imageBitmap = bmp, imageWidth = extent.first, imageMaxHeight = extent.second.toDouble())
                    }
                }
                chartPreview(path, pkg)?.let { preview ->
                    return DocBinary.Span("", preview, imageWidth = extent.first, imageMaxHeight = extent.second.toDouble())
                }
            }
        }
        val blip = node.descendants("blip").firstOrNull()
        val imagedata = node.descendants("imagedata").firstOrNull()
        val id = blip?.attr("r:embed") ?: blip?.attr("embed") ?: imagedata?.attr("r:id") ?: imagedata?.attr("id")
        if (id.isNullOrEmpty()) {
            shapeSpan(node, extent)?.let { return it }
            notes.add("DOCX 含未解析的图形对象")
            return null
        }
        val path = rels[id]
        if (path == null) {
            notes.add("DOCX 图片关系缺失 $id")
            return null
        }
        val bytes = pkg.bytes(path)
        if (bytes == null || bytes.isEmpty()) {
            notes.add("DOCX 图片数据缺失 $path")
            return null
        }
        val mime = imageMime(path, bytes)
        return DocBinary.Span(
            "",
            "data:$mime;base64," + Base64.getEncoder().encodeToString(bytes),
            imageWidth = extent.first,
            imageMaxHeight = extent.second.toDouble()
        )
    }

    private fun imageMime(path: String, bytes: ByteArray): String {
        val head = bytes.take(16).toByteArray()
        val hex = head.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        val text = String(bytes.take(256).toByteArray(), Charsets.ISO_8859_1)
        return when {
            hex.startsWith("89504E47") -> "image/png"
            hex.startsWith("FFD8FF") -> "image/jpeg"
            text.startsWith("GIF87a") || text.startsWith("GIF89a") -> "image/gif"
            hex.startsWith("424D") -> "image/bmp"
            hex.startsWith("D7CDC69A") || hex.startsWith("9AC6CDD7") -> "image/wmf"
            hex.startsWith("0100000058000000") -> "image/emf"
            hex.startsWith("52494646") && text.contains("WEBP", ignoreCase = true) -> "image/webp"
            text.contains("<svg", ignoreCase = true) -> "image/svg+xml"
            else -> when (path.substringAfterLast('.', "").lowercase()) {
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "gif" -> "image/gif"
                "bmp" -> "image/bmp"
                "svg" -> "image/svg+xml"
                "wmf" -> "image/wmf"
                "emf" -> "image/emf"
                "webp" -> "image/webp"
                else -> "application/octet-stream"
            }
        }
    }

    private fun smartArtSpan(
        node: Element,
        rels: Map<String, String>,
        pkg: OoxmlPackage,
        extent: Pair<Float, Float>
    ): DocBinary.Span? {
        val ids = node.descendants("relIds").firstOrNull() ?: return null
        val dataId = ids.attr("r:dm").ifBlank { ids.attr("dm") }
        val dataPath = rels[dataId] ?: return null
        val data = pkg.bytes(dataPath) ?: return null
        val layoutId = ids.attr("r:lo").ifBlank { ids.attr("lo") }
        val layout = rels[layoutId]?.let { pkg.bytes(it) }
        val widthPx = (extent.first * RENDER_PX_PER_PT).toInt().coerceIn(320, 4096)
        val heightPx = (extent.second * RENDER_PX_PER_PT).toInt().coerceIn(180, 4096)
        val bmp = runCatching { SmartArtCanvasRenderer.render(data, layout, widthPx, heightPx, themeColors(pkg)) }.getOrNull()
            ?: return null
        return DocBinary.Span("", imageBitmap = bmp, imageWidth = extent.first, imageMaxHeight = extent.second.toDouble())
    }

    private data class ChartSeriesData(val name: String, val values: List<Double>, val color: Int)

    private val chartPalette = intArrayOf(
        0xFF4472C4.toInt(), 0xFFED7D31.toInt(), 0xFFA5A5A5.toInt(), 0xFFFFC000.toInt(),
        0xFF5B9BD5.toInt(), 0xFF70AD47.toInt()
    )

    private fun renderExtendedChart(bytes: ByteArray, width: Int, height: Int, theme: Map<String, Int>): Bitmap? {
        val root = parseOoxmlXml(bytes).documentElement
        val plot = root.descendants("plotArea").firstOrNull() ?: return null
        val radar = plot.child("radarChart")
        val stock = plot.child("stockChart")
        val bmp = Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val title = root.descendants("title").firstOrNull()?.descendants("t")?.joinToString(" ") { it.textContent.trim() }.orEmpty()
        if (radar != null) {
            val series = radar.children("ser").mapIndexed { i, s -> readChartSeries(s, i, theme) }
            if (series.isNotEmpty()) drawRadarChart(c, series, readChartCategories(radar.children("ser").first()), width.toFloat(), height.toFloat(), title)
        } else if (stock != null) {
            val series = stock.children("ser").mapIndexed { i, s -> readChartSeries(s, i, theme) }
            if (series.isNotEmpty()) drawStockChart(c, series, readChartCategories(stock.children("ser").first()), width.toFloat(), height.toFloat(), title)
        } else {
            bmp.recycle()
            return null
        }
        return bmp
    }

    private fun readChartSeries(series: Element, index: Int, theme: Map<String, Int>): ChartSeriesData {
        val name = series.child("tx")?.descendants("strCache")?.firstOrNull()?.let { cache ->
            cache.children("pt").sortedBy { it.attrInt("idx") }.joinToString("") { it.child("v")?.textContent.orEmpty() }
        }?.ifBlank { null } ?: series.child("tx")?.child("v")?.textContent?.trim().orEmpty().ifBlank { "Series ${index + 1}" }
        val values = series.child("val")?.let { value ->
            val cache = value.descendants("numCache").firstOrNull() ?: value.descendants("numLit").firstOrNull()
            readChartNumbers(cache)
        }.orEmpty()
        val scheme = series.child("spPr")?.child("solidFill")?.child("schemeClr")?.attr("val")
        val rgb = series.child("spPr")?.child("solidFill")?.child("srgbClr")?.attr("val")
        val color = rgb?.let { parseColor(it, chartPalette[index % chartPalette.size]) }
            ?: scheme?.let { theme[it] }
            ?: chartPalette[index % chartPalette.size]
        return ChartSeriesData(name, values, color)
    }

    private fun readChartCategories(series: Element?): List<String> {
        val cat = series?.child("cat") ?: return emptyList()
        val str = cat.descendants("strCache").firstOrNull()?.let { cache ->
            val out = ArrayList<String>()
            for (point in cache.children("pt").sortedBy { it.attrInt("idx") }) {
                val idx = point.attrInt("idx", out.size)
                while (out.size <= idx) out.add("")
                out[idx] = point.child("v")?.textContent.orEmpty()
            }
            out
        }
        if (!str.isNullOrEmpty()) return str
        return readChartNumbers(cat.descendants("numCache").firstOrNull()).map { formatChartNumber(it) }
    }

    private fun readChartNumbers(cache: Element?): List<Double> {
        if (cache == null) return emptyList()
        val count = cache.child("ptCount")?.attrInt("val", 0) ?: 0
        val points = cache.children("pt").sortedBy { it.attrInt("idx") }
        if (points.isEmpty()) return emptyList()
        val out = ArrayList<Double>(maxOf(count, points.size))
        for (point in points) {
            val idx = point.attrInt("idx", out.size)
            while (out.size <= idx) out.add(0.0)
            out[idx] = point.child("v")?.textContent?.trim()?.toDoubleOrNull() ?: 0.0
        }
        return out
    }

    private fun drawRadarChart(
        c: Canvas,
        series: List<ChartSeriesData>,
        categories: List<String>,
        width: Float,
        height: Float,
        title: String
    ) {
        val n = maxOf(categories.size, series.maxOfOrNull { it.values.size } ?: 0, 3)
        val cx = width / 2f
        val cy = height / 2f + 8f
        val radius = minOf(width, height) * 0.31f
        val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD9E2F3.toInt(); style = Paint.Style.STROKE; strokeWidth = 1f }
        val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFB4C7E7.toInt(); style = Paint.Style.STROKE; strokeWidth = 1f }
        for (level in 1..4) {
            val path = Path()
            for (i in 0 until n) {
                val a = -Math.PI / 2 + i * 2 * Math.PI / n
                val r = radius * level / 4f
                val x = cx + r * cos(a); val y = cy + r * sin(a)
                if (i == 0) path.moveTo(x.toFloat(), y.toFloat()) else path.lineTo(x.toFloat(), y.toFloat())
            }
            path.close(); c.drawPath(path, grid)
        }
        val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f; color = 0xFF555555.toInt(); textAlign = Paint.Align.CENTER }
        for (i in 0 until n) {
            val a = -Math.PI / 2 + i * 2 * Math.PI / n
            c.drawLine(cx, cy, (cx + radius * cos(a)).toFloat(), (cy + radius * sin(a)).toFloat(), axis)
            val text = categories.getOrNull(i) ?: (i + 1).toString()
            c.drawText(text, (cx + (radius + 18f) * cos(a)).toFloat(), (cy + (radius + 18f) * sin(a)).toFloat() + 4f, label)
        }
        val maxValue = series.flatMap { it.values }.maxOrNull() ?: 1.0
        val minValue = series.flatMap { it.values }.minOrNull() ?: 0.0
        val range = (maxValue - minValue).takeIf { kotlin.math.abs(it) > 1e-9 } ?: 1.0
        for (s in series) {
            val path = Path()
            for (i in 0 until n) {
                val value = s.values.getOrElse(i) { minValue }
                val r = radius * ((value - minValue) / range).toFloat().coerceIn(0f, 1f)
                val a = -Math.PI / 2 + i * 2 * Math.PI / n
                val x = (cx + r * cos(a)).toFloat(); val y = (cy + r * sin(a)).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = s.color; style = Paint.Style.STROKE; strokeWidth = 2.2f })
            for (i in 0 until n) {
                val value = s.values.getOrElse(i) { minValue }
                val r = radius * ((value - minValue) / range).toFloat().coerceIn(0f, 1f)
                val a = -Math.PI / 2 + i * 2 * Math.PI / n
                c.drawCircle((cx + r * cos(a)).toFloat(), (cy + r * sin(a)).toFloat(), 2.8f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = s.color })
            }
        }
        drawChartTitleAndLegend(c, series, width, height, title)
    }

    private fun drawStockChart(
        c: Canvas,
        series: List<ChartSeriesData>,
        categories: List<String>,
        width: Float,
        height: Float,
        title: String
    ) {
        val n = maxOf(categories.size, series.maxOfOrNull { it.values.size } ?: 0, 1)
        val values = series.flatMap { it.values }
        val minValue = values.minOrNull() ?: 0.0
        val maxValue = values.maxOrNull() ?: 1.0
        val range = (maxValue - minValue).takeIf { kotlin.math.abs(it) > 1e-9 } ?: 1.0
        val box = RectF(58f, 42f, width - 24f, height - 58f)
        val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE0E0E0.toInt(); style = Paint.Style.STROKE; strokeWidth = 1f }
        val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10f; color = 0xFF666666.toInt() }
        for (i in 0..4) {
            val y = box.bottom - box.height() * i / 4f
            c.drawLine(box.left, y, box.right, y, grid)
            c.drawText(formatChartNumber(minValue + range * i / 4), box.left - 6f, y + 4f, text.apply { textAlign = Paint.Align.RIGHT })
        }
        val step = box.width() / n
        val high = series.firstOrNull { it.name.contains("high", true) }?.values ?: series.getOrNull(0)?.values.orEmpty()
        val low = series.firstOrNull { it.name.contains("low", true) }?.values ?: series.getOrNull(1)?.values.orEmpty()
        val open = series.firstOrNull { it.name.contains("open", true) }?.values
        val close = series.firstOrNull { it.name.contains("close", true) }?.values ?: series.getOrNull(2)?.values.orEmpty()
        val up = 0xFF4CAF50.toInt(); val down = 0xFFEF5350.toInt()
        for (i in 0 until n) {
            val x = box.left + step * (i + 0.5f)
            val hi = high.getOrNull(i) ?: maxValue; val lo = low.getOrNull(i) ?: minValue
            val yHi = box.bottom - ((hi - minValue) / range).toFloat() * box.height()
            val yLo = box.bottom - ((lo - minValue) / range).toFloat() * box.height()
            c.drawLine(x, yHi, x, yLo, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF555555.toInt(); strokeWidth = 1.2f })
            val cl = close.getOrNull(i) ?: hi
            val yClose = box.bottom - ((cl - minValue) / range).toFloat() * box.height()
            if (open != null) {
                val op = open.getOrNull(i) ?: cl
                val yOpen = box.bottom - ((op - minValue) / range).toFloat() * box.height()
                val color = if (cl >= op) up else down
                c.drawRect(x - step * 0.28f, minOf(yOpen, yClose), x + step * 0.28f, maxOf(yOpen, yClose), Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color })
            } else {
                c.drawCircle(x, yClose, 2.8f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = series.getOrNull(2)?.color ?: 0xFF4472C4.toInt() })
            }
            if (i % maxOf(1, n / 6) == 0) {
                c.drawText(categories.getOrNull(i) ?: (i + 1).toString(), x, box.bottom + 18f, text.apply { textAlign = Paint.Align.CENTER })
            }
        }
        drawChartTitleAndLegend(c, series, width, height, title)
    }

    private fun drawChartTitleAndLegend(c: Canvas, series: List<ChartSeriesData>, width: Float, height: Float, title: String) {
        val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f; color = 0xFF333333.toInt() }
        if (title.isNotBlank()) c.drawText(title, width / 2f, 20f, text.apply { textAlign = Paint.Align.CENTER })
        val item = (width - 24f) / maxOf(series.size, 1)
        series.forEachIndexed { i, s ->
            val x = 12f + item * i
            c.drawRect(x, height - 24f, x + 10f, height - 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = s.color })
            c.drawText(s.name, x + 14f, height - 15f, text.apply { textAlign = Paint.Align.LEFT })
        }
    }

    private fun formatChartNumber(value: Double): String {
        val a = kotlin.math.abs(value)
        return when {
            a >= 1e9 -> "%.1fB".format(value / 1e9)
            a >= 1e6 -> "%.1fM".format(value / 1e6)
            a >= 1e3 -> "%.1fK".format(value / 1e3)
            a >= 10 -> "%.0f".format(value)
            a >= 1 -> "%.1f".format(value).removeSuffix(".0")
            else -> "%.2f".format(value).trimEnd('0').trimEnd('.')
        }
    }

    private fun chartPreview(path: String, pkg: OoxmlPackage): String? {
        val rel = pkg.relationshipEntries(path).firstOrNull { it.type.endsWith("/image") && !it.external } ?: return null
        val bytes = pkg.bytes(rel.target) ?: return null
        val mime = imageMime(rel.target, bytes)
        return "data:$mime;base64," + Base64.getEncoder().encodeToString(bytes)
    }

    private fun drawingExtent(node: Element): Pair<Float, Float> {
        val extent = node.descendants("extent").firstOrNull() ?: node.descendants("ext").firstOrNull()
        val cx = extent?.attrLong("cx", 0) ?: 0
        val cy = extent?.attrLong("cy", 0) ?: 0
        if (cx > 0 && cy > 0) return (cx / EMU_PER_PT) to (cy / EMU_PER_PT)
        val style = node.descendants("rect").firstOrNull()?.attr("style").orEmpty()
        val w = Regex("(?:^|;)\\s*width\\s*:\\s*([0-9.]+)pt", RegexOption.IGNORE_CASE).find(style)?.groupValues?.get(1)?.toFloatOrNull()
        val h = Regex("(?:^|;)\\s*height\\s*:\\s*([0-9.]+)pt", RegexOption.IGNORE_CASE).find(style)?.groupValues?.get(1)?.toFloatOrNull()
        return (w?.takeIf { it > 0 } ?: 432f) to (h?.takeIf { it > 0 } ?: 252f)
    }

    private fun themeColors(pkg: OoxmlPackage): Map<String, Int> {
        val doc = pkg.xml("word/theme/theme1.xml") ?: return emptyMap()
        val scheme = doc.documentElement.descendants("clrScheme").firstOrNull() ?: return emptyMap()
        val out = HashMap<String, Int>()
        for (color in scheme.childElements()) {
            val value = color.childElements().firstOrNull()?.let { it.attr("val").ifBlank { it.attr("lastClr") } }
            val parsed = value?.takeIf { it.length == 6 }?.let { runCatching { it.toLong(16).toInt() or 0xFF000000.toInt() }.getOrNull() }
            if (parsed != null) out[color.localName] = parsed
        }
        return out
    }

    private fun shapeSpan(node: Element, extent: Pair<Float, Float>): DocBinary.Span? {
        val shape = node.descendants("wsp").firstOrNull() ?: return null
        val spPr = shape.child("spPr")
        val prst = spPr?.child("prstGeom")?.attr("prst")?.lowercase().orEmpty()
        val fill = spPr?.child("solidFill")?.child("srgbClr")?.attr("val")?.let { parseColor(it, Color.WHITE) } ?: Color.WHITE
        val line = spPr?.child("ln")?.child("solidFill")?.child("srgbClr")?.attr("val")?.let { parseColor(it, Color.BLACK) } ?: Color.BLACK
        val lineWidth = ((spPr?.child("ln")?.attrLong("w", 9525) ?: 9525L) / EMU_PER_PT * RENDER_PX_PER_PT).toFloat().coerceAtLeast(1f)
        val text = shape.descendants("txbx").flatMap { it.descendants("t") }.joinToString(" ") { it.textContent.trim() }
        val width = (extent.first * RENDER_PX_PER_PT).toInt().coerceIn(8, 4096)
        val height = (extent.second * RENDER_PX_PER_PT).toInt().coerceIn(8, 4096)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val path = shapePath(prst, width.toFloat(), height.toFloat())
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = line
            style = Paint.Style.STROKE
            this.strokeWidth = lineWidth
        }
        c.drawPath(path, fillPaint)
        c.drawPath(path, stroke)
        if (text.isNotBlank()) drawTextInRect(c, text, RectF(4f, 4f, width - 4f, height - 4f), Color.BLACK)
        return DocBinary.Span("", imageBitmap = bmp, imageWidth = extent.first, imageMaxHeight = extent.second.toDouble())
    }

    private fun shapePath(prst: String, width: Float, height: Float): Path {
        val p = Path()
        when (prst) {
            "ellipse" -> p.addOval(RectF(0f, 0f, width, height), Path.Direction.CW)
            "roundrect" -> p.addRoundRect(RectF(0f, 0f, width, height), minOf(width, height) * 0.12f, minOf(width, height) * 0.12f, Path.Direction.CW)
            "triangle" -> {
                p.moveTo(width / 2f, 0f); p.lineTo(width, height); p.lineTo(0f, height); p.close()
            }
            "rttriangle" -> {
                p.moveTo(0f, 0f); p.lineTo(width, height); p.lineTo(0f, height); p.close()
            }
            "diamond" -> {
                p.moveTo(width / 2f, 0f); p.lineTo(width, height / 2f); p.lineTo(width / 2f, height); p.lineTo(0f, height / 2f); p.close()
            }
            "chevron" -> {
                p.moveTo(0f, 0f); p.lineTo(width * 0.72f, 0f); p.lineTo(width, height / 2f); p.lineTo(width * 0.72f, height); p.lineTo(0f, height); p.lineTo(width * 0.28f, height / 2f); p.close()
            }
            "rightarrow" -> {
                p.moveTo(0f, height * 0.32f); p.lineTo(width * 0.62f, height * 0.32f); p.lineTo(width * 0.62f, 0f); p.lineTo(width, height / 2f); p.lineTo(width * 0.62f, height); p.lineTo(width * 0.62f, height * 0.68f); p.lineTo(0f, height * 0.68f); p.close()
            }
            else -> p.addRect(RectF(0f, 0f, width, height), Path.Direction.CW)
        }
        return p
    }

    private fun drawTextInRect(c: Canvas, text: String, rect: RectF, color: Int) {
        if (rect.isEmpty) return
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = minOf(16f, rect.height() * 0.35f)
            this.color = color
            typeface = Typeface.DEFAULT
        }
        var layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, rect.width().toInt().coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        var attempts = 0
        while (layout.height > rect.height() && attempts++ < 6) {
            paint.textSize *= 0.85f
            layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, rect.width().toInt().coerceAtLeast(1))
                .setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        }
        val y = rect.top + (rect.height() - layout.height) / 2f
        c.save(); c.translate(rect.left, y); layout.draw(c); c.restore()
    }

    private fun parseColor(value: String, fallback: Int): Int =
        value.takeIf { it.length == 6 }?.let { runCatching { it.toLong(16).toInt() or 0xFF000000.toInt() }.getOrNull() } ?: fallback

    private class StreamingRenderer(
        private val model: DocumentModel,
        private val maxPages: Int,
        private val longEdge: Int
    ) {
        private data class ParagraphLayout(
            val layout: StaticLayout,
            val before: Float,
            val after: Float,
            val bulletIndent: Float,
            val bulletSize: Float,
            val lineHeight: Float = 0f
        )

        private class FixedLineHeightSpan(private val height: Int) : LineHeightSpan {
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

        private class IndentSpan(private val first: Int, private val rest: Int) : LeadingMarginSpan {
            override fun getLeadingMargin(firstLine: Boolean): Int = if (firstLine) first else rest
            override fun drawLeadingMargin(
                canvas: Canvas?, paint: Paint?, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int,
                text: CharSequence?, start: Int, end: Int, first: Boolean, layout: Layout?
            ) = Unit
        }

        private val limit = maxPages.coerceAtLeast(1)
        private val out = LinkedHashMap<Int, ByteArray>()
        private val notes = ArrayList(model.notes)
        private var page: PageSetup? = null
        private var bitmap: Bitmap? = null
        private var canvas: Canvas? = null
        private var y = 0f
        private var pageOpen = false
        private var pageHasContent = false
        private var pageIndex = 0
        private var truncated = false
        private var activeSection: DocumentSection? = null
        private var pageSection: DocumentSection? = null
        private var pageNumberNo = 1
        private var currentPageNo = 1
        private var sectionFirstPagePending = true
        private var currentPageIsSectionFirst = true

        fun render(): DocCanvasRenderer.Result {
            if (model.sections.none { it.blocks.isNotEmpty() }) notes.add("正文是空的")
            var failure: String? = null
            try {
                for ((sectionIndex, section) in model.sections.withIndex()) {
                    if (out.size >= limit) { truncated = true; break }
                    val continues = sectionIndex > 0 && canContinue(section)
                    if (sectionIndex > 0 && !continues) {
                        finishPage()
                        page = null
                    }
                    activeSection = section
                    if (!continues) {
                        sectionFirstPagePending = true
                        section.pageStart?.let { pageNumberNo = it }
                    }
                    for (block in section.blocks) {
                        if (out.size >= limit) { truncated = true; break }
                        try {
                            when (block) {
                                is DocumentBlock.Paragraph -> drawParagraph(block.para, section.page)
                                is DocumentBlock.Table -> drawTable(block.table, section.page)
                            }
                        } catch (ex: Exception) {
                            notes.add("DOCX 内容块绘制失败：${ex.message ?: ex.javaClass.simpleName}")
                        }
                    }
                    if (truncated) break
                }
            } catch (ex: Exception) {
                failure = ex.message ?: ex.javaClass.simpleName
            }
            finishPage()
            if (truncated) notes.add("达到页数上限，后面的内容没有排成图片")
            val unsupported = failure?.let { mapOf(pageIndex to it) } ?: emptyMap()
            return DocCanvasRenderer.Result(Collections.unmodifiableMap(out), unsupported, notes)
        }

        private fun canContinue(section: DocumentSection): Boolean =
            section.breakType == "continuous" && page == section.page

        private fun pageScale(setup: PageSetup): Float =
            longEdge.coerceAtLeast(1) / maxOf(setup.width, setup.height)

        private fun startPage(setup: PageSetup) {
            if (pageOpen || out.size >= limit) return
            val k = pageScale(setup)
            val image = Bitmap.createBitmap(
                (setup.width * k).toInt().coerceAtLeast(1),
                (setup.height * k).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            val c = Canvas(image)
            c.scale(k, k)
            c.drawColor(Color.WHITE)
            bitmap = image
            canvas = c
            page = setup
            y = setup.top
            pageOpen = true
            pageHasContent = false
            pageSection = activeSection
            currentPageNo = pageNumberNo
            currentPageIsSectionFirst = sectionFirstPagePending
        }

        private fun finishPage() {
            if (!pageOpen || !pageHasContent) {
                bitmap?.recycle()
                bitmap = null
                canvas = null
                pageOpen = false
                page = null
                return
            }
            val image = bitmap ?: return
            val c = canvas
            val setup = page
            val sec = pageSection
            if (c != null && setup != null && sec != null) {
                drawHeaderFooter(c, sec, setup)
            }
            val jpg = ByteArrayOutputStream()
            image.compress(Bitmap.CompressFormat.JPEG, 92, jpg)
            out[pageIndex] = jpg.toByteArray()
            pageIndex++
            pageNumberNo++
            if (pageSection != null) sectionFirstPagePending = false
            pageSection = null
            image.recycle()
            bitmap = null
            canvas = null
            pageOpen = false
            page = null
        }

        private fun ensurePage(setup: PageSetup) {
            if (!pageOpen || page != setup) {
                finishPage()
                startPage(setup)
            }
        }

        private fun newPage(setup: PageSetup) {
            finishPage()
            startPage(setup)
        }

        private fun drawParagraph(p: DocBinary.Para, setup: PageSetup) {
            if (out.size >= limit) { truncated = true; return }
            if (p.pageBreakBefore && pageOpen && pageHasContent) newPage(setup)
            ensurePage(setup)
            val c = canvas ?: return
            val singleImage = p.spans.singleOrNull { it.image != null || it.imageBitmap != null }
            if (singleImage != null && p.spans.all { it.image != null || it.imageBitmap != null || it.text.isBlank() }) {
                drawImageParagraph(p, singleImage, setup)
                return
            }
            if (p.tabs.isNotEmpty() && p.spans.any { it.text.contains('\t') } && p.spans.none { it.image != null || it.imageBitmap != null }) {
                drawTabbedParagraph(p, setup)
                return
            }
            val bitmaps = ArrayList<Bitmap>()
            try {
                val block = buildParagraphLayout(p, setup.contentWidth, bitmaps)
                var line = 0
                while (line < block.layout.lineCount) {
                    if (out.size >= limit) { truncated = true; return }
                    if (!pageOpen || y >= setup.height - setup.bottom - 0.5f) newPage(setup)
                    val canvasNow = canvas ?: return
                    val remaining = setup.height - setup.bottom - y
                    val lineTop = block.layout.getLineTop(line)
                    val firstBottom = block.layout.getLineTop(line + 1)
                    val lineHeight = firstBottom - lineTop
                    if (lineHeight > remaining && pageHasContent) {
                        newPage(setup)
                        continue
                    }
                    if (lineHeight > setup.contentHeight) error("单行文字超过一页高")
                    var end = line + 1
                    while (end < block.layout.lineCount && block.layout.getLineTop(end + 1) - lineTop <= remaining) end++
                    val h = (block.layout.getLineTop(end) - lineTop).toFloat()
                    val before = if (line == 0) block.before else 0f
                    if (before > 0f && y + before + h > setup.height - setup.bottom && pageHasContent) {
                        newPage(setup)
                        continue
                    }
                    y += before
                    if (line == 0 && p.textBoxes.isNotEmpty()) {
                        drawFloatingTextBoxes(p, setup, y)
                    }
                    canvasNow.save()
                    canvasNow.clipRect(setup.left, y, setup.left + setup.contentWidth, y + h)
                    canvasNow.translate(setup.left, y - lineTop)
                    block.layout.draw(canvasNow)
                    canvasNow.restore()
                    if (line == 0 && p.level > 0) {
                        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                            textSize = block.bulletSize
                            color = Color.BLACK
                            typeface = Typeface.DEFAULT
                        }
                        canvasNow.drawText("•", setup.left + block.bulletIndent, y + block.layout.getLineBaseline(0) - lineTop, paint)
                    }
                    pageHasContent = true
                    y += h
                    line = end
                    if (line < block.layout.lineCount) newPage(setup)
                }
                y += block.after
            } finally {
                bitmaps.forEach { runCatching { it.recycle() } }
            }
        }

        private fun drawImageParagraph(p: DocBinary.Para, span: DocBinary.Span, setup: PageSetup) {
            val k = pageScale(setup)
            val targetW = span.imageWidth?.takeIf { it > 0 } ?: setup.contentWidth
            val targetH = span.imageMaxHeight?.toFloat()?.takeIf { it > 0 } ?: 255f
            val decoded = if (span.imageBitmap != null) span.imageBitmap else {
                DocCanvasRenderer.decodeImage(
                    span.image!!,
                    (targetW * k).toInt().coerceAtLeast(1),
                    (targetH * k).toInt().coerceAtLeast(1),
                    ArrayList()
                )
            }
            try {
                val aspect = decoded.height.toFloat() / decoded.width.coerceAtLeast(1)
                var drawW = targetW
                var drawH = drawW * aspect
                if (drawH > targetH) {
                    drawH = targetH
                    drawW = drawH / aspect
                }
                val fit = minOf(1f, setup.contentWidth / drawW.coerceAtLeast(1f), setup.contentHeight / drawH.coerceAtLeast(1f))
                drawW *= fit
                drawH *= fit
                val before = p.before * TWIP_TO_PT
                val after = p.after * TWIP_TO_PT
                if (pageOpen && pageHasContent && y + before + drawH > setup.height - setup.bottom) newPage(setup)
                ensurePage(setup)
                val c = canvas ?: return
                y += before
                val x = when (p.jc) {
                    1 -> setup.left + (setup.contentWidth - drawW) / 2f
                    2 -> setup.left + setup.contentWidth - drawW
                    else -> setup.left + p.indLeft * TWIP_TO_PT
                }
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                c.drawBitmap(decoded, null, RectF(x, y, x + drawW, y + drawH), paint)
                pageHasContent = true
                y += drawH + after
            } finally {
                if (span.imageBitmap == null) decoded.recycle()
            }
        }

        private fun drawTable(table: DocxTableRenderer.PreparedTable, setup: PageSetup) {
            var stopped = false
            DocxTableRenderer.renderEach(table, (setup.contentHeight - 4f).coerceAtLeast(1f)) { image ->
                if (stopped) {
                    image.bitmap.recycle()
                    false
                } else {
                    drawTableImage(image, setup)
                    if (out.size >= limit) {
                        stopped = true
                        truncated = true
                    }
                    !stopped
                }
            }
        }

        private fun drawTableImage(image: DocxTableRenderer.Image, setup: PageSetup) {
            if (out.size >= limit) { truncated = true; image.bitmap.recycle(); return }
            ensurePage(setup)
            val naturalW = image.widthPt.coerceAtLeast(1f)
            val naturalH = image.heightPt.coerceAtLeast(1f)
            val fit = minOf(1f, setup.contentWidth / naturalW, setup.contentHeight / naturalH)
            val drawW = naturalW * fit
            val drawH = naturalH * fit
            if (pageOpen && pageHasContent && y + drawH > setup.height - setup.bottom) newPage(setup)
            ensurePage(setup)
            val c = canvas ?: run {
                image.bitmap.recycle()
                return
            }
            val x = when (image.alignment) {
                0 -> setup.left + image.indentPt
                2 -> setup.left + setup.contentWidth - drawW - image.indentPt
                else -> setup.left + (setup.contentWidth - drawW) / 2f + image.indentPt
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            c.drawBitmap(image.bitmap, null, RectF(x, y, x + drawW, y + drawH), paint)
            pageHasContent = true
            y += drawH + 4f
            image.bitmap.recycle()
        }

        private data class TabSeg(val span: DocBinary.Span, val text: String)

        private fun drawHeaderFooter(c: Canvas, section: DocumentSection, setup: PageSetup) {
            val isFirst = section.titlePage && currentPageIsSectionFirst
            val even = section.evenAndOdd && (currentPageNo % 2 == 0)
            val header = when {
                isFirst -> section.headerFirst
                even -> section.headerEven
                else -> section.headerDefault
            }
            val footer = when {
                isFirst -> section.footerFirst
                even -> section.footerEven
                else -> section.footerDefault
            }
            if (header.isNotEmpty()) {
                var hy = section.headerDistance
                for (p in header) {
                    hy += drawFlowParagraph(c, p, setup, hy, setup.contentWidth, currentPageNo, currentPageNo)
                }
            }
            if (footer.isNotEmpty()) {
                val measureBitmaps = ArrayList<Bitmap>()
                var total = 0f
                try {
                    for (p in footer) {
                        val block = buildParagraphLayout(p, setup.contentWidth, measureBitmaps, currentPageNo, currentPageNo)
                        total += block.before + block.layout.height + block.after
                        measureBitmaps.forEach { runCatching { it.recycle() } }
                        measureBitmaps.clear()
                    }
                } finally {
                    measureBitmaps.forEach { runCatching { it.recycle() } }
                }
                var fy = setup.height - section.footerDistance - total
                if (fy < setup.height * 0.72f) fy = setup.height * 0.72f
                for (p in footer) {
                    fy += drawFlowParagraph(c, p, setup, fy, setup.contentWidth, currentPageNo, currentPageNo)
                }
            }
        }

        private fun drawFlowParagraph(
            c: Canvas,
            p: DocBinary.Para,
            setup: PageSetup,
            top: Float,
            width: Float,
            pageNo: Int,
            totalPages: Int
        ): Float {
            val bitmaps = ArrayList<Bitmap>()
            try {
                val block = buildParagraphLayout(p, width, bitmaps, pageNo, totalPages)
                val contentTop = top + block.before
                c.save()
                c.clipRect(setup.left, contentTop - 1f, setup.left + width, contentTop + block.layout.height + 1f)
                c.translate(setup.left, contentTop)
                block.layout.draw(c)
                c.restore()
                if (p.borderBottomPt > 0f) {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = p.borderBottomColor ?: 0xFF808080.toInt()
                        style = Paint.Style.STROKE
                        strokeWidth = p.borderBottomPt.coerceAtLeast(0.4f)
                    }
                    val lineY = contentTop + block.layout.height + 1f
                    c.drawLine(setup.left, lineY, setup.left + setup.contentWidth, lineY, paint)
                }
                return block.before + block.layout.height + block.after
            } finally {
                bitmaps.forEach { runCatching { it.recycle() } }
            }
        }

        private fun drawFloatingTextBoxes(p: DocBinary.Para, setup: PageSetup, anchorTopY: Float) {
            val c = canvas ?: return
            for (tb in p.textBoxes) {
                val x = setup.left + tb.offsetXPt
                val boxTop = anchorTopY + tb.offsetYPt
                val boxW = tb.widthPt.coerceAtLeast(1f)
                val boxH = tb.heightPt.coerceAtLeast(1f)
                c.save()
                c.clipRect(x, boxTop, x + boxW, boxTop + boxH)
                c.drawRect(x, boxTop, x + boxW, boxTop + boxH, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    style = Paint.Style.FILL
                })
                if (tb.borderW > 0f) {
                    c.drawRect(x, boxTop, x + boxW, boxTop + boxH, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = tb.borderColor ?: Color.BLACK
                        style = Paint.Style.STROKE
                        strokeWidth = tb.borderW
                    })
                }
                val innerW = (boxW - tb.padLeftPt - tb.padRightPt).coerceAtLeast(1f)
                val bottomLimit = boxTop + boxH - tb.padBottomPt
                var cy = boxTop + tb.padTopPt
                val bitmaps = ArrayList<Bitmap>()
                try {
                    for (ip in tb.paragraphs) {
                        val block = buildParagraphLayout(ip, innerW, bitmaps, textBox = true)
                        cy += block.before
                        if (cy >= bottomLimit) break
                        c.save()
                        c.translate(x + tb.padLeftPt, cy - block.layout.getLineTop(0))
                        block.layout.draw(c)
                        c.restore()
                        cy += block.layout.height + block.after
                    }
                } finally {
                    bitmaps.forEach { runCatching { it.recycle() } }
                }
                c.restore()
            }
        }

        private fun drawTabbedParagraph(p: DocBinary.Para, setup: PageSetup) {
            if (p.pageBreakBefore && pageOpen && pageHasContent) newPage(setup)
            ensurePage(setup)
            val maxSpanSize = p.spans.maxOfOrNull { it.size } ?: 0.0
            val maxSize = maxOf(maxSpanSize, p.defaultSize.takeIf { it > 0 } ?: 0.0).coerceAtLeast(1.0)
            val lineH = p.lineHeightPt.takeIf { it > 0f }
                ?: (maxSize * 1.15 * (if (p.lineSpacingMult > 0f) p.lineSpacingMult else 1.25f)).toFloat()
            val before = p.before * TWIP_TO_PT
            val after = p.after * TWIP_TO_PT
            if (pageOpen && pageHasContent && y + before + lineH > setup.height - setup.bottom) newPage(setup)
            ensurePage(setup)
            val c = canvas ?: return
            y += before
            val groups = ArrayList<ArrayList<TabSeg>>()
            var cur = ArrayList<TabSeg>()
            for (span in p.spans) {
                val parts = span.text.split('\t')
                for ((i, part) in parts.withIndex()) {
                    if (i > 0) {
                        groups.add(cur)
                        cur = ArrayList()
                    }
                    if (part.isNotEmpty()) cur.add(TabSeg(span, part))
                }
            }
            groups.add(cur)
            val groupPaints = groups.map { g -> g.map { makeSegPaint(it.span) } }
            val basePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = maxSize.toFloat()
                color = Color.BLACK
                isSubpixelText = true
            }
            val fm = basePaint.fontMetrics
            val baselineY = y + (lineH - (fm.descent - fm.ascent)) / 2f - fm.ascent
            var x = setup.left + p.indLeft * TWIP_TO_PT + p.indFirst * TWIP_TO_PT
            c.save()
            c.clipRect(setup.left, y - 1f, setup.left + setup.contentWidth, y + lineH + 1f)
            drawTabGroup(c, groups[0], groupPaints[0], x, baselineY)
            x += tabGroupWidth(groups[0], groupPaints[0])
            for (gi in 1 until groups.size) {
                val stop = chooseTabStop(p.tabs, x - setup.left)
                val stopX = setup.left + (stop?.posTwips ?: p.indLeft) * TWIP_TO_PT
                val gw = tabGroupWidth(groups[gi], groupPaints[gi])
                val gs = when (stop?.align ?: 0) {
                    2 -> stopX - gw
                    1 -> stopX - gw / 2f
                    else -> stopX
                }
                val leader = stop?.leader ?: 0
                if (leader > 0 && gs > x + 1f) {
                    drawLeader(c, x + 1.5f, gs - 2f, baselineY, leader)
                }
                drawTabGroup(c, groups[gi], groupPaints[gi], gs, baselineY)
                x = gs + gw
            }
            c.restore()
            pageHasContent = true
            y += lineH + after
        }

        private fun chooseTabStop(tabs: List<DocBinary.TabStop>, relX: Float): DocBinary.TabStop? {
            for (t in tabs) {
                if (t.posTwips * TWIP_TO_PT > relX + 0.5f) return t
            }
            return tabs.lastOrNull()
        }

        private fun makeSegPaint(span: DocBinary.Span): TextPaint {
            val style = (if (span.bold) Typeface.BOLD else 0) or (if (span.italic) Typeface.ITALIC else 0)
            val base = span.fontName?.takeIf { it.isNotBlank() }
                ?.let { runCatching { Typeface.create(it, Typeface.NORMAL) }.getOrNull() } ?: Typeface.DEFAULT
            val tf = if (style != 0) Typeface.create(base, style) else base
            return TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = span.size.coerceAtLeast(1.0).toFloat()
                color = (span.color ?: Color.BLACK) or 0xFF000000.toInt()
                typeface = tf
                isSubpixelText = true
            }
        }

        private fun tabGroupWidth(group: List<TabSeg>, paints: List<TextPaint>): Float {
            var w = 0f
            for (i in group.indices) w += paints[i].measureText(group[i].text)
            return w
        }

        private fun drawTabGroup(c: Canvas, group: List<TabSeg>, paints: List<TextPaint>, startX: Float, baselineY: Float) {
            var cx = startX
            for (i in group.indices) {
                val seg = group[i]
                val paint = paints[i]
                c.drawText(seg.text, cx, baselineY, paint)
                val w = paint.measureText(seg.text)
                if (seg.span.underline) {
                    val up = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = paint.color
                        style = Paint.Style.STROKE
                        strokeWidth = max(0.6f, paint.textSize * 0.055f)
                    }
                    val uy = baselineY + max(0.8f, paint.textSize * 0.1f)
                    c.drawLine(cx, uy, cx + w, uy, up)
                }
                cx += w
            }
        }

        private fun drawLeader(c: Canvas, fromX: Float, toX: Float, baselineY: Float, leader: Int) {
            if (toX <= fromX) return
            when (leader) {
                1 -> {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.FILL }
                    val y = baselineY - 0.8f
                    var dx = fromX
                    while (dx <= toX) {
                        c.drawCircle(dx, y, 0.55f, paint)
                        dx += 4.6f
                    }
                }
                2 -> {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 0.7f
                    }
                    val y = baselineY - 1f
                    var dx = fromX
                    while (dx < toX) {
                        c.drawLine(dx, y, min(dx + 2.2f, toX), y, paint)
                        dx += 4.2f
                    }
                }
                3 -> {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 0.7f
                    }
                    val y = baselineY + 0.8f
                    c.drawLine(fromX, y, toX, y, paint)
                }
            }
        }

        private fun buildParagraphLayout(
            p: DocBinary.Para,
            width: Float,
            bitmaps: MutableList<Bitmap>,
            pageNo: Int = 0,
            totalPages: Int = 0,
            textBox: Boolean = false
        ): ParagraphLayout {
            val left = p.indLeft * TWIP_TO_PT + maxOf(p.level - 1, 0) * 16.5f
            val first = p.indFirst * TWIP_TO_PT
            val bullet = p.level > 0
            val bulletGap = if (bullet) 12f else 0f
            val restIndent = left + bulletGap
            val firstIndent = if (bullet) restIndent + first else left + first
            val ss = SpannableStringBuilder()
            var maxSize = p.defaultSize.takeIf { it > 0.0 } ?: 10.5
            var hasImage = false
            for (span in p.spans) {
                if (span.image != null || span.imageBitmap != null) {
                    hasImage = true
                    val bmp = paragraphImage(span, width, bitmaps)
                    val start = ss.length
                    ss.append("\uFFFC")
                    ss.setSpan(ImageSpan(bmp, ImageSpan.ALIGN_BOTTOM), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    continue
                }
                if (span.text.isEmpty()) continue
                var text = span.text
                if (pageNo > 0 && (text.indexOf('\u0001') >= 0 || text.indexOf('\u0002') >= 0)) {
                    text = text.replace("\u0001", pageNo.toString())
                        .replace("\u0002", (if (totalPages > 0) totalPages else pageNo).toString())
                }
                // 文本框里的楷体/宋体在 WPS 中一个半角空格约半个字宽，安卓默认字体只有约 1/4 字宽
                if (textBox) text = text.replace(' ', '\u2002')
                val start = ss.length
                ss.append(text)
                val size = span.size.coerceAtLeast(1.0)
                maxSize = max(maxSize, size)
                ss.setSpan(AbsoluteSizeSpan(size.roundToInt().coerceAtLeast(1), true), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                val style = (if (span.bold) Typeface.BOLD else 0) or (if (span.italic) Typeface.ITALIC else 0)
                val family = span.fontName?.takeIf { it.isNotBlank() }
                if (family != null) {
                    if (style != 0) {
                        ss.setSpan(FontFamilyStyleSpan(family, style), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } else {
                        ss.setSpan(TypefaceSpan(family), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                } else if (style != 0) {
                    ss.setSpan(StyleSpan(style), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                span.color?.let { ss.setSpan(ForegroundColorSpan(it or 0xFF000000.toInt()), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE) }
                if (span.underline) {
                    ss.setSpan(UnderlineSpan(), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            if (ss.isEmpty()) {
                val start = ss.length
                val ds = (p.defaultSize.takeIf { it > 0.0 } ?: maxSize).coerceAtLeast(1.0)
                maxSize = max(maxSize, ds)
                ss.append(" ")
                ss.setSpan(AbsoluteSizeSpan(ds.roundToInt().coerceAtLeast(1), true), start, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val lineHeight = p.lineHeightPt.takeIf { it > 0f }
                ?: (maxSize * 1.15 * (if (p.lineSpacingMult > 0f) p.lineSpacingMult else 1.25f)).toFloat()
            ss.setSpan(IndentSpan(ceil(firstIndent).toInt(), ceil(restIndent).toInt()), 0, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (!hasImage && lineHeight > 0f) {
                ss.setSpan(FixedLineHeightSpan(lineHeight.roundToInt().coerceAtLeast(1)), 0, ss.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val align = when (p.jc) {
                1 -> Layout.Alignment.ALIGN_CENTER
                2 -> Layout.Alignment.ALIGN_OPPOSITE
                else -> Layout.Alignment.ALIGN_NORMAL
            }
            val builder = StaticLayout.Builder.obtain(
                ss, 0, ss.length,
                TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    isSubpixelText = true
                    typeface = Typeface.DEFAULT
                    color = Color.BLACK
                },
                floor(width).toInt().coerceAtLeast(1)
            ).setAlignment(align)
            if (hasImage) {
                builder.setLineSpacing(0f, 1.25f)
            } else {
                builder.setLineSpacing(0f, 1f).setIncludePad(false)
                if (textBox) builder.setMaxLines(1)
                if (p.jc == 3) builder.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
            }
            val layout = builder.build()
            return ParagraphLayout(layout, p.before * TWIP_TO_PT, p.after * TWIP_TO_PT, left, (maxSize * 0.55).toFloat(), lineHeight)
        }

        private fun paragraphImage(
            span: DocBinary.Span,
            width: Float,
            bitmaps: MutableList<Bitmap>
        ): Bitmap {
            val direct = span.imageBitmap != null
            val maxWidth = (span.imageWidth ?: width).coerceIn(1f, width).toInt().coerceAtLeast(1)
            val maxHeight = (span.imageMaxHeight ?: 255.0).toFloat().coerceAtLeast(1f).toInt().coerceAtLeast(1)
            val src = if (direct) span.imageBitmap!! else DocCanvasRenderer.decodeImage(span.image!!, maxWidth, maxHeight, bitmaps)
            val scale = minOf(maxWidth.toFloat() / src.width, maxHeight.toFloat() / src.height, 1f)
            if (scale >= 0.999f) return DocCanvasRenderer.drawWidthPt(src, src.width.toFloat())
            val scaled = Bitmap.createScaledBitmap(src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1), true)
            if (!direct) src.recycle()
            bitmaps.add(scaled)
            return DocCanvasRenderer.drawWidthPt(scaled, scaled.width.toFloat())
        }
    }
}
