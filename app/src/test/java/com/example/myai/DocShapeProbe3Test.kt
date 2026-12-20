package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.DocBinary
import com.example.myai.util.EmfSvg
import com.example.myai.util.PptBinary
import com.example.myai.util.SvgSanitizer
import com.example.myai.util.WmfSvg
import org.junit.Test
import java.io.File

/**
 * 一次性量测（2026-12-03 图形排版问题）：把这份 doc 的绘图对象全摊开写到文本里，
 * 包括 PlcSpa 锚点、OfficeArt 形状几何/尺寸、正文最终拿到的图 span 尺寸。
 * 结果文件：.scratch/fix1203/probe.txt（不依赖 stdout，方便 gradle -q 跑）。
 */
class DocShapeProbe3Test {

    private val out = StringBuilder()

    @Test
    fun dump() {
        val f = File("../.scratch/fix1203/user-doc.doc")
        org.junit.Assume.assumeTrue("样本文件不在，跳过量测", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val wd = cf.read("WordDocument")!!
        val flags = u16(wd, 0x0A)
        val table = cf.read(if (((flags shr 9) and 1) == 1) "1Table" else "0Table")!!
        val data = cf.read("Data")

        out.appendLine("FIB flags=$flags ccpText=" + i32(wd, 0x4C))
        out.appendLine("table=${table.size} data=${data?.size ?: -1}")

        // 1) 所有 OfficeArt 容器：形状清单（几何、rect、填充、线、文本 id）
        for ((tag, b) in listOf("Table" to table, "Data" to data)) {
            if (b == null) continue
            var i = 0
            var n = 0
            while (i + 8 <= b.size && n < 60) {
                val vi = u16(b, i); val type = u16(b, i + 2); val len = i32(b, i + 4)
                if ((vi and 0xF) == 0xF && type == 0xF004 && len in 8..4_000_000 && i + 8L + len <= b.size) {
                    n++
                    out.appendLine("== container [$tag @$i] len=$len ==")
                    val shapes = runCatching { PptBinary.officeArtShapes(b.copyOfRange(i, i + 8 + len)) }
                        .getOrDefault(emptyList())
                    for (s in shapes) {
                        val geom = s.prop(0x380)
                        val svg = runCatching { DocBinary.vectorShapeSvg(s) }.getOrNull()
                        val wh = svg?.let { Regex("width=\"([0-9.]+)\" height=\"([0-9.]+)\"").find(it)?.groupValues?.drop(1) }
                        out.appendLine("  id=${s.id} group=${s.isGroup} geom=$geom rect=[${s.left},${s.top},${s.right},${s.bottom}] " +
                            "hasRect=${s.hasRect} wU=${s.widthUnits} hU=${s.heightUnits} svg=${wh?.joinToString("x")} " +
                            "fill=${s.colorOf(PptBinary.P_FILL_COLOR)} line=${s.colorOf(PptBinary.P_LINE_COLOR)} " +
                            "custom=${s.complex[PptBinary.P_GEOM_VERTICES] != null} txid=${s.prop(PptBinary.P_TEXT_ID)} " +
                            "rot=${"%.1f".format(s.rotationDeg)} name=${s.name().take(24)}")
                    }
                    i += 8 + len
                } else i += 2
            }
            out.appendLine("[$tag] containers=$n")
        }

        // 2) 正文最终 span：文字/图，图按渲染器同样的算法算出最终 pt
        val doc = DocBinary.open(cf)!!
        out.appendLine("== warnings ==")
        doc.warnings.forEach { out.appendLine("  $it") }
        out.appendLine("== paragraphs (${doc.paragraphs.size}) image spans ==")
        val contentW = 595f - 48f - 48f
        val contentH = 842f - 48f - 48f
        doc.paragraphs.forEachIndexed { pi, p ->
            p.spans.forEachIndexed { si, s ->
                val img = s.image ?: return@forEachIndexed
                val raw = java.util.Base64.getDecoder().decode(img.substringAfter(",", ""))
                out.appendLine("p=$pi s=$si kind=${img.take(22)} bytes=${raw.size} " +
                    "declW=${s.imageWidth} declH=${s.imageMaxHeight} | ${measure(img, raw, contentW, contentH)}")
            }
        }
        File(".scratch/fix1203/probe.txt").let {
            it.parentFile?.mkdirs()
            it.writeText(out.toString())
        }
        File("../.scratch/fix1203/probe.txt").let {
            it.parentFile?.mkdirs()
            it.writeText(out.toString())
        }
    }

    /** 复刻 DocCanvasRenderer 的定尺寸：SVG 按 width/height 属性，位图按像素，元文件按 viewBox。 */
    private fun measure(uri: String, raw: ByteArray, contentW: Float, contentH: Float): String {
        return try {
            when {
                uri.startsWith("data:image/svg") -> {
                    val xml = String(raw, Charsets.UTF_8)
                    val root = Regex("<svg[^>]*>").find(xml)?.value ?: return "no-root"
                    fun a(n: String) = Regex("\\b$n=\"([0-9.]+)\"").find(root)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
                    val w = a("width"); val h = a("h" + "eight")
                    val g = Regex("<g transform=\"([^\"]+)\"").findAll(xml).joinToString(" | ") { it.groupValues[1] }
                    "svg ${w}x${h}px lines=${xml.count { it == '\n' }} g=[$g]"
                }
                uri.startsWith("data:image/emf") -> {
                    val e = EmfSvg.svg(raw, includeText = false) ?: return "emf-fail"
                    val clean = SvgSanitizer.sanitize(e.svg)
                    val vb = Regex("viewBox=\"([-0-9. ]+)\"").find(clean)?.groupValues?.get(1)
                    "emf viewBox=[$vb] texts=${e.texts.size}"
                }
                uri.startsWith("data:image/wmf") -> {
                    val w = WmfSvg.svg(raw) ?: return "wmf-fail"
                    "wmf box=[${w.box?.joinToString(" ") ?: "?"}] texts=${w.texts.size}"
                }
                else -> {
                    val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(raw)) ?: return "bitmap-fail"
                    "bmp ${img.width}x${img.height}px"
                }
            }
        } catch (ex: Exception) {
            "err ${ex.javaClass.simpleName}: ${ex.message}"
        }
    }

    private fun u16(b: ByteArray, at: Int) = if (at + 2 > b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun i32(b: ByteArray, at: Int) = if (at + 4 > b.size) 0 else (b[at].toInt() and 0xFF) or
        ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
}
