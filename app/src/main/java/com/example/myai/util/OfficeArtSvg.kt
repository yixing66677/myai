package com.example.myai.util

import java.util.Base64

/**
 * OfficeArt/Escher 预设几何 → SVG（doc/ppt 共用）。
 * 坐标按 [PptBinary.EscherShape] 的口径：1/8 磅。没有锚点的 Word 形状用各几何的默认尺寸，
 * 由上层按文档流插入；颜色走 [PptBinary.EscherShape.colorOf]，由主题/ColorMap 解成真实 RGB。
 */
object OfficeArtSvg {

    private const val DEFAULT_FILL = "#D9E2F3"
    private const val DEFAULT_LINE = "#7F8C8D"

    private val SUPPORTED = setOf(0, 1, 2, 12, 22)

    fun supports(geom: Int): Boolean = geom in SUPPORTED

    fun dataUri(shape: PptBinary.EscherShape): String? {
        val svg = svg(shape) ?: return null
        return "data:image/svg+xml;base64," + Base64.getEncoder().encodeToString(svg.toByteArray(Charsets.UTF_8))
    }

    fun svg(shape: PptBinary.EscherShape): String? {
        if (shape.isGroup) return null
        val geom = shape.prop(0x380) ?: return null
        // 10=picture：图片走 DocBinary 的位图链路，不能拿预设几何重复画
        if (geom == 10) return null
        val anchored = shape.hasRect && shape.widthUnits > 0 && shape.heightUnits > 0 &&
            kotlin.math.abs(shape.widthUnits) < 1_000_000 && kotlin.math.abs(shape.heightUnits) < 1_000_000
        val wPt = if (anchored) shape.widthUnits / 8.0 else when (geom) { 12 -> 120.0; else -> 180.0 }
        val hPt = if (anchored) shape.heightUnits / 8.0 else when (geom) { 12 -> 110.0; 2 -> 120.0; else -> 100.0 }
        val w = maxOf(8.0, wPt * 96.0 / 72.0)
        val h = maxOf(8.0, hPt * 96.0 / 72.0)
        val fill = color(shape.colorOf(PptBinary.P_FILL_COLOR), DEFAULT_FILL)
        val stroke = color(shape.colorOf(PptBinary.P_LINE_COLOR), DEFAULT_LINE)
        val lw = (shape.prop(PptBinary.P_LINE_WIDTH)?.toDouble() ?: 12700.0) / 12700.0
            .coerceIn(0.75, 6.0) * 96.0 / 72.0

        val body = when (geom) {
            1 -> { // roundRect
                val r = minOf(w, h) * 0.16
                """<rect x="${lw / 2}" y="${lw / 2}" width="${w - lw}" height="${h - lw}" rx="$r" ry="$r"/>"""
            }
            2 -> { // ellipse
                """<ellipse cx="${w / 2}" cy="${h / 2}" rx="${(w - lw) / 2}" ry="${(h - lw) / 2}"/>"""
            }
            12 -> cylinder(w, h, lw, fill, stroke)
            22 -> { // snip1Rect：剪去同侧两角
                val c = minOf(w, h) * 0.22
                """<polygon points="${lw / 2},${lw / 2} ${w - c},${lw / 2} ${w - lw / 2},$c ${w - lw / 2},${h - c} ${w - c},${h - lw / 2} ${lw / 2},${h - lw / 2}"/>"""
            }
            else -> """<rect x="${lw / 2}" y="${lw / 2}" width="${w - lw}" height="${h - lw}"/>"""
        }
        val common = """fill="$fill" stroke="$stroke" stroke-width="$lw" stroke-linejoin="round""""
        val inner = if (geom == 12) body.replace("@@COMMON@@", common) else "<g $common>$body</g>"
        return """<svg xmlns="http://www.w3.org/2000/svg" width="${w.toInt()}" height="${h.toInt()}" viewBox="0 0 $w $h">$inner</svg>"""
    }

    /** 圆柱：渐变侧壁 + 完整顶椭圆 + 底弧，避免在缩略图里看成普通方块。 */
    private fun cylinder(w: Double, h: Double, lw: Double, fill: String, stroke: String): String {
        val rx = w / 2.0
        val ry = minOf(w, h) * 0.16
        val top = ry
        val bottom = h - ry
        val body = "M 0 $top L 0 $bottom A $rx $ry 0 0 0 $w $bottom L $w $top A $rx $ry 0 0 1 0 $top Z"
        return """<defs><linearGradient id="cyl" x1="0" x2="1"><stop offset="0" stop-color="#ffffff" stop-opacity="0.38"/><stop offset="0.45" stop-color="#ffffff" stop-opacity="0"/><stop offset="1" stop-color="#000000" stop-opacity="0.20"/></linearGradient></defs>""" +
            """<g @@COMMON@@><path d="$body" fill="$fill" stroke="$stroke" stroke-width="$lw"/>""" +
            """<path d="$body" fill="url(#cyl)" stroke="none"/>""" +
            """<ellipse cx="${w / 2}" cy="$top" rx="$rx" ry="$ry" fill="#ffffff" opacity="0.20" stroke="$stroke" stroke-width="$lw"/></g>"""
    }

    private fun color(ref: PptBinary.ColorRef?, fallback: String): String =
        ref?.toString()?.takeIf { it.startsWith("#") && it.length == 7 } ?: fallback
}