package com.example.myai.util

object PptTextLayout {

    fun indentPoints(raw: Int): Double {
        if (raw < 0) return 0.0
        val v = if (raw > 0x7FFF) raw - 0x10000 else raw
        return if (v <= 0) 0.0 else PptBinary.toPoints(v)
    }

    fun spacePoints(raw: Int): Double? {
        if (raw < 0 || raw and 0xF != 0) return null
        val pts = (raw ushr 4) and 0xFFFFFFF
        return if (pts in 1..600) pts.toDouble() else null
    }

    fun lineSpacing(p: PptBinary.EffPara): Float {
        val v = p.lineSpacingValue
        return if (v in 10..600) maxOf(v, 115) / 100f else 1.15f
    }

    fun bullet(p: PptBinary.EffPara, fonts: List<String>, body: Boolean, num: Int): String? {
        val c = p.bulletChar
        val valid = c >= 0 && c and 0xFFFF != 0 && c and 0xFFFF != 0xFFFF
        if (!p.bulleted && !(body && valid)) return null
        if (!valid) return if (p.bulleted) "•" else null
        if (c and 0x00010000 != 0) return if (num > 0) "$num." else null
        val ch = c and 0xFFFF
        glyph(fonts.getOrNull(p.bulletFont) ?: fonts.firstOrNull(), ch)?.let { return it }
        if (body && ch in WINGDINGS_GLYPHS) return WINGDINGS_GLYPHS[ch]
        return runCatching { String(Character.toChars(ch)) }.getOrNull() ?: "•"
    }

    private fun glyph(fontName: String?, ch: Int): String? {
        val name = fontName?.trim()?.lowercase() ?: return null
        val symbol = name.contains("wingdings") || name.contains("webdings") ||
            name == "symbol" || name == "marlett" || name.contains("symbol ")
        if (!symbol) return null
        val table = when {
            name == "symbol" -> SYMBOL_GLYPHS
            name.contains("webdings") -> WEBDINGS_GLYPHS
            else -> WINGDINGS_GLYPHS
        }
        return table[ch]
    }

    private val WINGDINGS_GLYPHS = mapOf(
        0x6C to "●", 0x6D to "●", 0x6E to "■", 0x6F to "□", 0x70 to "□", 0x71 to "❑",
        0x72 to "❒", 0x73 to "⬧", 0x74 to "⧫", 0x75 to "◆", 0x76 to "❖", 0x77 to "⬥",
        0xA0 to "▪", 0xA1 to "⚪", 0xA8 to "✓", 0xF8 to "✗", 0xFD to "☐", 0xFE to "☑"
    )

    private val WEBDINGS_GLYPHS = mapOf(
        0x6E to "▶", 0x6F to "▶", 0x70 to "▶", 0x71 to "▶", 0x74 to "♦", 0xA0 to "•"
    )

    private val SYMBOL_GLYPHS = mapOf(
        0xB7 to "•", 0x6C to "●", 0x6D to "○", 0x6E to "■", 0x6F to "□", 0x70 to "◆", 0x71 to "◇"
    )
}
