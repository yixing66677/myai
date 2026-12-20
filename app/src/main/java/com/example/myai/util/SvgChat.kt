package com.example.myai.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import com.caverock.androidsvg.SVG
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * 聊天里的 SVG 支持：
 *  - 现象：Unlimited-SVG 这类微调模型只输出「内部元素」（<defs>/<g>/<path>…），没有 <svg> 根、
 *    没有 xmlns/viewBox，结尾却又带 </svg>；直接贴出去是不合法 XML，安卓也画不出来。
 *  - 标准 SVG（带根、带 viewBox）也要能画。
 * 本工具负责「补壳 + 规整 + 光栅化」，渲染结果交给全屏图片查看器显示。
 */
object SvgChat {

    private val SVG_ROOT = Regex("<svg\\b", RegexOption.IGNORE_CASE)
    private val XML_DECL = Regex("^\\s*<\\?xml[^>]*>", RegexOption.IGNORE_CASE)
    private val ROOT_TAG = Regex("<svg\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val NUM = Regex("-?\\d+(?:\\.\\d+)?")

    /** 片段起始元素白名单：出现在行首就认为可能是 SVG 片段的开头（不能太宽，否则正文会被误判）。 */
    private val FRAG_START = Regex(
        "^\\s*<(?:svg|g|defs|path|rect|circle|ellipse|polygon|polyline|line|text|tspan|mask|clipPath|" +
            "pattern|linearGradient|radialGradient|filter|use|symbol|style|image)\\b",
        RegexOption.IGNORE_CASE
    )

    /** 代码块语言标记是否表示 SVG。 */
    fun isSvgLang(lang: String): Boolean {
        val l = lang.trim().lowercase()
        return l == "svg" || l == "svg+xml" || l == "image/svg+xml" || l == "images/svg+xml"
    }

    /** 该文本是否以 SVG 元素开头（供 Markdown 切段用，要求整段以 </svg> 收尾）。 */
    fun startsWithSvgElement(line: String): Boolean = FRAG_START.containsMatchIn(line)

    /** 文本是否是 SVG：标准根，或「片段」（以 SVG 元素开头、以 </svg> 收尾）。 */
    fun looksLikeSvg(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || !t.contains('<') || !t.contains('>')) return false
        if (SVG_ROOT.containsMatchIn(t)) return true
        return t.endsWith("</svg>", ignoreCase = true) && FRAG_START.containsMatchIn(t)
    }

    /**
     * 补壳并规整：缺 <svg> 根就补一个（viewBox 按坐标范围估算），缺 viewBox 就补，
     * 缺 </svg> 就补上；返回可直接交给 AndroidSVG 的完整 XML。失败（语法错误）返回 null。
     */
    fun normalize(raw: String): String? {
        val xml = normalizeXml(raw) ?: return null
        // 自检一遍：AndroidSVG 解析不过就当失败，界面回退成源码，不静默丢内容。
        return try { SVG.getFromString(xml); xml } catch (_: Throwable) { null }
    }

    /**
     * 只做补壳/补属性/规整，不做 AndroidSVG 解析自检——
     * 解析依赖 android.util.Xml，JVM 单元测试里跑不了，这一层单独暴露给测试与排查用。
     */
    fun normalizeXml(raw: String): String? {
        var t = raw.trim()
        if (t.isEmpty()) return null
        t = XML_DECL.replace(t, "").trim()
        if (t.isEmpty()) return null

        val side = guessSide(t)
        val root = ROOT_TAG.find(t)?.value
        if (root == null) {
            t = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 $side $side\">\n$t"
        } else {
            var tag = root
            if (!tag.contains("xmlns", ignoreCase = true)) tag = tag.replaceFirst(">", " xmlns=\"http://www.w3.org/2000/svg\">")
            if (!tag.contains("viewBox", ignoreCase = true)) tag = tag.replaceFirst(">", " viewBox=\"0 0 $side $side\">")
            if (tag != root) t = t.replace(root, tag)
        }
        if (!t.endsWith("</svg>", ignoreCase = true)) t += "\n</svg>"

        return try { SvgSanitizer.sanitize(t) } catch (_: Throwable) { null }
    }

    /**
     * 光栅化成位图。[maxWidth]/[maxHeight] 是像素上限，等比缩放并限制总像素量，避免大图 OOM。
     */
    fun renderBitmap(raw: String, maxWidth: Int, maxHeight: Int, background: Int = Color.WHITE): Bitmap? {
        val xml = normalize(raw) ?: return null
        return try {
            val probe = SVG.getFromString(xml)
            val box = probe.documentViewBox
            var vw = box?.width() ?: 0f
            var vh = box?.height() ?: 0f
            if (vw <= 0f || vh <= 0f) {
                vw = probe.documentWidth.takeIf { it > 0f } ?: 1024f
                vh = probe.documentHeight.takeIf { it > 0f } ?: 1024f
            }
            if (vw <= 0f || vh <= 0f) return null

            var w = maxWidth.coerceAtLeast(1).toFloat()
            var h = w * (vh / vw)
            if (h > maxHeight) {
                h = maxHeight.toFloat()
                w = h * (vw / vh)
            }
            val pixels = w.toLong() * h.toLong()
            if (pixels > MAX_PIXELS) {
                val k = sqrt(MAX_PIXELS.toDouble() / pixels.toDouble())
                w = (w * k).toFloat()
                h = (h * k).toFloat()
            }
            val bw = w.toInt().coerceIn(1, maxWidth)
            val bh = h.toInt().coerceIn(1, maxHeight)

            val svg = SVG.getFromString(withRootSize(xml, bw, bh))
            val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(background)
            svg.renderToCanvas(canvas, RectF(0f, 0f, bw.toFloat(), bh.toFloat()))
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 估算画布尺寸：把路径数据/坐标属性里的数值取最大值，按正方形画布给 viewBox。
     * Unlimited-SVG 的输出固定铺在 1024 方画布里，这里能得到 1024；图标类（24 栅格）同样适用。
     */
    private fun guessSide(xml: String): Int {
        var maxV = 0.0
        fun scan(s: String) {
            NUM.findAll(s).forEach { m ->
                val v = m.value.toDoubleOrNull() ?: return@forEach
                if (v > maxV) maxV = v
            }
        }
        Regex("\\bd\\s*=\\s*\"([^\"]*)\"").findAll(xml).forEach { scan(it.groupValues[1]) }
        Regex("\\bpoints\\s*=\\s*\"([^\"]*)\"").findAll(xml).forEach { scan(it.groupValues[1]) }
        Regex("\\b(?:x|y|cx|cy|r|x1|y1|x2|y2|width|height)\\s*=\\s*\"([0-9.]+)\"").findAll(xml)
            .forEach { scan(it.groupValues[1]) }
        return ceil(maxV).toInt().coerceIn(16, 4096)
    }

    /** AndroidSVG 按文档自身 width/height 1:1 落笔，必须把根尺寸改成位图像素，图才会铺满。 */
    private fun withRootSize(xml: String, w: Int, h: Int): String {
        val root = ROOT_TAG.find(xml)?.value ?: return xml
        var tag = root
        for ((n, v) in listOf("width" to w.toString(), "height" to h.toString())) {
            val re = Regex("\\b$n\\s*=\\s*\"[^\"]*\"")
            tag = if (re.containsMatchIn(tag)) re.replaceFirst(tag, "$n=\"$v\"")
            else tag.replaceFirst(">", " $n=\"$v\">")
        }
        return if (tag == root) xml else xml.replaceFirst(root, tag)
    }

    private const val MAX_PIXELS = 6_000_000L
}
