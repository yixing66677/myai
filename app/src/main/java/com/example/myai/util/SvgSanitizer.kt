package com.example.myai.util

object SvgSanitizer {
    fun sanitize(xml: String): String {
        var out = xml
        val match = Regex("""viewBox\s*=\s*["']([^"']+)["']""").find(xml)
        var viewW = 340.0
        var viewH = 120.0
        if (match != null) {
            val v = match.groupValues[1].trim().split(Regex("[,\\s]+")).mapNotNull { it.toDoubleOrNull() }
            if (v.size == 4 && v.all { it.isFinite() } && v[2] != 0.0 && v[3] != 0.0) {
                val x = if (v[2] < 0.0) v[0] + v[2] else v[0]
                val y = if (v[3] < 0.0) v[1] + v[3] else v[1]
                viewW = kotlin.math.abs(v[2])
                viewH = kotlin.math.abs(v[3])
                out = out.replace(match.value, "viewBox=\"$x $y $viewW $viewH\"")
            } else {
                out = out.replace(match.value, "viewBox=\"0 0 $viewW $viewH\"")
            }
        } else {
            out = setRootAttr(out, "viewBox", "0 0 $viewW $viewH")
        }
        // AndroidSVG 对百分号根尺寸的解析在不同版本上不稳定；显式换成 viewBox 的像素尺寸，
        // 圆柱顶椭圆、侧壁和自定义路径都会按同一坐标系光栅化。
        out = setRootAttr(out, "width", if (hasPercentRootAttr(out, "width")) viewW.toString() else null,
            defaultValue = viewW.toString(), forceIfMissing = true)
        out = setRootAttr(out, "height", if (hasPercentRootAttr(out, "height")) viewH.toString() else null,
            defaultValue = viewH.toString(), forceIfMissing = true)
        return Regex("<rect\\b[^>]*>").replace(out) { m ->
            val tag = m.value
            val x = Regex("\\bx=\"([^\"]+)\"").find(tag)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            val y = Regex("\\by=\"([^\"]+)\"").find(tag)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            val w = Regex("\\bwidth=\"([^\"]+)\"").find(tag)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            val h = Regex("\\bheight=\"([^\"]+)\"").find(tag)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            if (w >= 0.0 && h >= 0.0) tag else {
                var fixed = tag
                if (w < 0.0) {
                    fixed = fixed.replace(Regex("\\bx=\"[^\"]+\""), "x=\"${x + w}\"")
                        .replace(Regex("\\bwidth=\"[^\"]+\""), "width=\"${-w}\"")
                }
                if (h < 0.0) {
                    fixed = fixed.replace(Regex("\\by=\"[^\"]+\""), "y=\"${y + h}\"")
                        .replace(Regex("\\bheight=\"[^\"]+\""), "height=\"${-h}\"")
                }
                fixed
            }
        }
    }

    private fun hasPercentRootAttr(xml: String, name: String): Boolean {
        val root = Regex("<svg\\b[^>]*>").find(xml)?.value ?: return false
        return Regex("\\b$name\\s*=\\s*[\"']\\s*\\d+(?:\\.\\d+)?%\\s*[\"']").containsMatchIn(root)
    }

    private fun setRootAttr(
        xml: String, name: String, value: String?, defaultValue: String? = null, forceIfMissing: Boolean = false
    ): String {
        val root = Regex("<svg\\b[^>]*>").find(xml)?.value ?: return xml
        val attr = Regex("\\b$name\\s*=\\s*[\"'][^\"']*[\"']")
        val has = attr.containsMatchIn(root)
        val effective = value ?: if (forceIfMissing && !has) defaultValue else null
        val updated = when {
            effective != null && has -> attr.replace(root, "$name=\"$effective\"")
            effective != null -> root.replace(">", " $name=\"$effective\">")
            else -> root
        }
        return xml.replace(root, updated)
    }
}
