package com.example.myai.util

import android.graphics.Typeface
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import org.w3c.dom.Element

/**
 * DOCX 样式表解析：docDefaults → 默认段落样式(Normal) → pStyle 继承链 → 字符样式(rStyle) → 直接格式。
 * 只解析排版需要的那部分属性，缺失时保持原有默认行为，避免影响没有 styles.xml 的文档。
 */
internal class DocxStyleSheet private constructor(
    private val defaultPPr: Element?,
    private val defaultRPr: Element?,
    private val paraStyles: Map<String, StyleDef>,
    private val charStyles: Map<String, StyleDef>,
    private val defaultParaId: String?,
    private val themeFonts: Map<String, String>
) {

    private data class StyleDef(
        val id: String,
        val basedOn: String?,
        val pPr: Element?,
        val rPr: Element?
    )

    data class RProps(
        val bold: Boolean = false,
        val italic: Boolean = false,
        val underline: Boolean = false,
        val size: Double = 11.0,
        val color: Int? = null,
        val fontEastAsia: String = "",
        val fontAscii: String = "",
        val fontHAnsi: String = ""
    ) {
        val fontName: String
            get() = fontEastAsia.ifBlank { fontAscii.ifBlank { fontHAnsi } }
    }

    data class Border(val widthPt: Float, val color: Int?, val spacePt: Float)

    data class PProps(
        val jc: Int = 0,
        val indLeft: Int = 0,
        val indFirst: Int = 0,
        val before: Int = 0,
        val after: Int = 0,
        val numId: String = "",
        val ilvl: Int = 0,
        val line: Int = 0,
        val lineRule: Int = 0,
        val tabs: List<DocBinary.TabStop> = emptyList(),
        val pageBreakBefore: Boolean = false,
        val snapToGrid: Boolean = true,
        val outlineLvl: Int = -1,
        val borderBottom: Border? = null
    )

    fun paragraphStyleId(pPr: Element?): String? =
        pPr?.child("pStyle")?.attr("val")?.takeIf { it.isNotBlank() }

    fun resolveMarkRPr(pStyle: String?, pPr: Element?): RProps {
        val chain = paraChain(pStyle)
        var out = RProps()
        out = applyRPr(out, defaultRPr)
        for (s in chain) out = applyRPr(out, s.rPr)
        out = applyRPr(out, pPr?.child("rPr"))
        return out
    }

    fun resolveRunRPr(pStyle: String?, rPr: Element?): RProps {
        val chain = paraChain(pStyle)
        var out = RProps()
        out = applyRPr(out, defaultRPr)
        for (s in chain) out = applyRPr(out, s.rPr)
        val rStyle = rPr?.child("rStyle")?.attr("val")?.takeIf { it.isNotBlank() }
        if (rStyle != null) {
            for (s in styleChain(rStyle, charStyles)) out = applyRPr(out, s.rPr)
        }
        out = applyRPr(out, rPr)
        return out
    }

    fun resolvePProps(pStyle: String?, directPPr: Element?, markSizePt: Double): PProps {
        val chain = paraChain(pStyle)
        val layers = ArrayList<Element?>()
        layers.add(defaultPPr)
        for (s in chain) layers.add(s.pPr)
        layers.add(directPPr)

        var jc = 0
        var leftTwips: Int? = null
        var leftChars: Int? = null
        var firstTwips: Int? = null
        var firstChars: Int? = null
        var hangTwips: Int? = null
        var hangChars: Int? = null
        var firstIsHanging = false
        var before = 0
        var after = 0
        var beforeLines: Int? = null
        var afterLines: Int? = null
        var numId = ""
        var ilvl = 0
        var line = 0
        var lineRule = 0
        var pageBreakBefore = false
        var snapToGrid = true
        var outlineLvl = -1
        var borderBottom: Border? = null
        val tabs = LinkedHashMap<Int, DocBinary.TabStop>()

        for (layer in layers) {
            if (layer == null) continue
            layer.child("jc")?.attr("val")?.lowercase()?.takeIf { it.isNotBlank() }?.let {
                jc = when (it) {
                    "center" -> 1
                    "right", "end" -> 2
                    "both", "distribute", "thaidistribute", "lowkashida", "mediumkashida", "highkashida" -> 3
                    else -> 0
                }
            }
            layer.child("ind")?.let { ind ->
                if (hasAttr(ind, "left")) {
                    leftTwips = ind.attrInt("left", 0); leftChars = null
                } else if (hasAttr(ind, "start")) {
                    leftTwips = ind.attrInt("start", 0); leftChars = null
                } else if (hasAttr(ind, "leftChars")) {
                    leftChars = ind.attrInt("leftChars", 0); leftTwips = null
                }
                if (hasAttr(ind, "firstLine")) {
                    firstTwips = ind.attrInt("firstLine", 0); firstChars = null
                    hangTwips = null; hangChars = null; firstIsHanging = false
                } else if (hasAttr(ind, "firstLineChars")) {
                    firstChars = ind.attrInt("firstLineChars", 0); firstTwips = null
                    hangTwips = null; hangChars = null; firstIsHanging = false
                } else if (hasAttr(ind, "hanging")) {
                    hangTwips = ind.attrInt("hanging", 0); hangChars = null
                    firstTwips = null; firstChars = null; firstIsHanging = true
                } else if (hasAttr(ind, "hangingChars")) {
                    hangChars = ind.attrInt("hangingChars", 0); hangTwips = null
                    firstTwips = null; firstChars = null; firstIsHanging = true
                }
            }
            layer.child("spacing")?.let { sp ->
                if (hasAttr(sp, "before")) { before = sp.attrInt("before", 0); beforeLines = null }
                else if (hasAttr(sp, "beforeLines")) beforeLines = sp.attrInt("beforeLines", 0)
                if (hasAttr(sp, "after")) { after = sp.attrInt("after", 0); afterLines = null }
                else if (hasAttr(sp, "afterLines")) afterLines = sp.attrInt("afterLines", 0)
                if (hasAttr(sp, "line")) {
                    line = sp.attrInt("line", 0)
                    lineRule = when (sp.attr("lineRule").lowercase()) {
                        "exact" -> 1
                        "atleast" -> 2
                        else -> 0
                    }
                }
            }
            layer.child("numPr")?.let { np ->
                val nid = np.child("numId")?.attr("val")
                if (nid != null) numId = if (nid == "0") "" else nid
                val lv = np.child("ilvl")?.attr("val")
                if (lv != null) ilvl = lv.toIntOrNull() ?: 0
            }
            layer.child("tabs")?.let { ts ->
                for (tab in ts.children("tab")) {
                    val pos = tab.attrInt("pos", 0)
                    val valName = tab.attr("val").lowercase()
                    if (valName == "clear") {
                        tabs.remove(pos)
                        continue
                    }
                    val align = when (valName) {
                        "center" -> 1
                        "right", "end" -> 2
                        else -> 0
                    }
                    val leader = when (tab.attr("leader").lowercase()) {
                        "dot", "middledot" -> 1
                        "hyphen" -> 2
                        "underscore" -> 3
                        else -> 0
                    }
                    tabs[pos] = DocBinary.TabStop(pos, align, leader)
                }
            }
            layer.child("pageBreakBefore")?.let {
                pageBreakBefore = onOff(it)
            }
            layer.child("snapToGrid")?.let {
                snapToGrid = onOff(it)
            }
            layer.child("outlineLvl")?.let {
                outlineLvl = it.attrInt("val", -1)
            }
            layer.child("pBdr")?.child("bottom")?.let { bottom ->
                val valName = bottom.attr("val").lowercase()
                borderBottom = if (valName.isBlank() || valName == "none" || valName == "nil") null else {
                    val sz = bottom.attrInt("sz", 4).coerceAtLeast(0)
                    val colorRaw = bottom.attr("color")
                    val color = if (colorRaw.length == 6) parseHex(colorRaw) else null
                    Border((sz / 8f).coerceAtLeast(0.25f), color, bottom.attrInt("space", 0).toFloat())
                }
            }
        }

        val charTwips = markSizePt.coerceAtLeast(1.0) * 20.0 / 100.0
        val left = leftTwips ?: leftChars?.let { (it * charTwips).toInt() } ?: 0
        val first = if (firstIsHanging) {
            -((hangTwips ?: hangChars?.let { (it * charTwips).toInt() } ?: 0))
        } else {
            firstTwips ?: firstChars?.let { (it * charTwips).toInt() } ?: 0
        }
        val lineTwips = (markSizePt.coerceAtLeast(1.0) * 1.3 * 20.0).toInt()
        val beforeResolved = if (beforeLines != null && !hasExplicitTwips(layers, "before")) {
            (beforeLines * lineTwips / 100.0).toInt()
        } else before
        val afterResolved = if (afterLines != null && !hasExplicitTwips(layers, "after")) {
            (afterLines * lineTwips / 100.0).toInt()
        } else after
        return PProps(
            jc = jc,
            indLeft = left,
            indFirst = first,
            before = beforeResolved,
            after = afterResolved,
            numId = numId,
            ilvl = ilvl,
            line = line,
            lineRule = lineRule,
            tabs = tabs.values.sortedBy { it.posTwips },
            pageBreakBefore = pageBreakBefore,
            snapToGrid = snapToGrid,
            outlineLvl = outlineLvl,
            borderBottom = borderBottom
        )
    }

    private fun hasExplicitTwips(layers: List<Element?>, which: String): Boolean {
        for (layer in layers.asReversed()) {
            val sp = layer?.child("spacing") ?: continue
            if (hasAttr(sp, which)) return true
        }
        return false
    }

    private fun paraChain(pStyle: String?): List<StyleDef> {
        val id = pStyle?.takeIf { it.isNotBlank() && paraStyles.containsKey(it) } ?: defaultParaId
        return styleChain(id, paraStyles)
    }

    private fun styleChain(id: String?, map: Map<String, StyleDef>): List<StyleDef> {
        if (id.isNullOrBlank()) return emptyList()
        val out = ArrayList<StyleDef>()
        val seen = HashSet<String>()
        var cur: String? = id
        while (!cur.isNullOrBlank() && seen.add(cur)) {
            val def = map[cur] ?: break
            out.add(def)
            cur = def.basedOn
        }
        out.reverse()
        return out
    }

    private fun applyRPr(base: RProps, rPr: Element?): RProps {
        if (rPr == null) return base
        var bold = base.bold
        var italic = base.italic
        var underline = base.underline
        var size = base.size
        var color = base.color
        var eastAsia = base.fontEastAsia
        var ascii = base.fontAscii
        var hAnsi = base.fontHAnsi

        rPr.child("b")?.let { bold = onOff(it) }
        rPr.child("i")?.let { italic = onOff(it) }
        rPr.child("u")?.let {
            val v = it.attr("val").lowercase()
            underline = v.isBlank() || v != "none"
        }
        rPr.child("sz")?.attr("val")?.toDoubleOrNull()?.let {
            if (it > 0) size = it / 2.0
        }
        rPr.child("color")?.let { c ->
            val v = c.attr("val")
            color = when {
                v.equals("auto", ignoreCase = true) -> null
                v.length == 6 -> parseHex(v)
                else -> color
            }
        }
        rPr.child("rFonts")?.let { f ->
            val ea = f.attr("eastAsia")
            val eaTheme = f.attr("eastAsiaTheme")
            if (ea.isNotBlank()) eastAsia = ea
            else if (eaTheme.isNotBlank()) themeFonts[eaTheme]?.let { eastAsia = it }
            val asc = f.attr("ascii")
            val ascTheme = f.attr("asciiTheme")
            if (asc.isNotBlank()) ascii = asc
            else if (ascTheme.isNotBlank()) themeFonts[ascTheme]?.let { ascii = it }
            val h = f.attr("hAnsi")
            val hTheme = f.attr("hAnsiTheme")
            if (h.isNotBlank()) hAnsi = h
            else if (hTheme.isNotBlank()) themeFonts[hTheme]?.let { hAnsi = it }
        }
        return RProps(bold, italic, underline, size, color, eastAsia, ascii, hAnsi)
    }

    private fun hasAttr(e: Element, name: String): Boolean {
        val attrs = e.attributes
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            if (a.localName == name || a.nodeName == name) return true
        }
        return false
    }

    private fun onOff(e: Element): Boolean {
        val v = e.attr("val").lowercase()
        return v != "0" && v != "false" && v != "off"
    }

    private fun parseHex(value: String): Int? =
        runCatching { value.toLong(16).toInt() or 0xFF000000.toInt() }.getOrNull()

    companion object {
        fun parse(pkg: OoxmlPackage): DocxStyleSheet {
            val doc = pkg.xml("word/styles.xml")
            val defaultPPr: Element?
            val defaultRPr: Element?
            val paras = HashMap<String, StyleDef>()
            val chars = HashMap<String, StyleDef>()
            var defaultParaId: String? = null
            if (doc != null) {
                val dd = doc.documentElement.child("docDefaults")
                defaultPPr = dd?.child("pPrDefault")?.child("pPr")
                defaultRPr = dd?.child("rPrDefault")?.child("rPr")
                for (s in doc.documentElement.children("style")) {
                    val id = s.attr("styleId")
                    if (id.isBlank()) continue
                    val def = StyleDef(
                        id = id,
                        basedOn = s.child("basedOn")?.attr("val")?.takeIf { it.isNotBlank() },
                        pPr = s.child("pPr"),
                        rPr = s.child("rPr")
                    )
                    when (s.attr("type").lowercase()) {
                        "paragraph" -> {
                            paras[id] = def
                            if (s.attr("default") == "1" || s.attr("default").equals("true", true)) defaultParaId = id
                        }
                        "character" -> chars[id] = def
                    }
                }
            } else {
                defaultPPr = null
                defaultRPr = null
            }
            val themeFonts = HashMap<String, String>()
            pkg.xml("word/theme/theme1.xml")?.documentElement
                ?.descendants("fontScheme")?.firstOrNull()?.let { scheme ->
                    for (kind in listOf("majorFont", "minorFont")) {
                        val font = scheme.child(kind) ?: continue
                        val prefix = if (kind == "majorFont") "major" else "minor"
                        font.child("latin")?.attr("typeface")?.takeIf { it.isNotBlank() }?.let {
                            themeFonts["${prefix}HAnsi"] = it
                            themeFonts["${prefix}Ascii"] = it
                        }
                        font.child("ea")?.attr("typeface")?.takeIf { it.isNotBlank() }?.let {
                            themeFonts["${prefix}EastAsia"] = it
                        }
                    }
                }
            return DocxStyleSheet(defaultPPr, defaultRPr, paras, chars, defaultParaId, themeFonts)
        }

        fun empty(): DocxStyleSheet = DocxStyleSheet(null, null, emptyMap(), emptyMap(), null, emptyMap())
    }
}
/** 字体族 + 粗斜体合并到一个 Span，避免 TypefaceSpan 后应用把 StyleSpan 的粗体覆盖掉。 */
internal class FontFamilyStyleSpan(
    private val family: String,
    private val style: Int
) : MetricAffectingSpan() {
    override fun updateDrawState(paint: TextPaint) {
        paint.typeface = Typeface.create(family, style)
        paint.isFakeBoldText = (style and Typeface.BOLD) != 0
    }

    override fun updateMeasureState(paint: TextPaint) {
        paint.typeface = Typeface.create(family, style)
        paint.isFakeBoldText = (style and Typeface.BOLD) != 0
    }
}
