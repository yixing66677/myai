package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.DocBinary
import com.example.myai.util.EmfSvg
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * 一次性探针：把用户文档里的图表 EMF 转成 SVG，分别量「图形坐标范围」和「文字坐标范围」。
 * 用户判断：文字大小和 WPS 一致，是图形本体被压小了——用这个探针证实是哪一边尺度不对。
 */
class DocEmfScaleProbeTest {

    private val out = StringBuilder()

    @Test
    fun probe() {
        val f = File("../.scratch/fix1203/user-doc.doc")
        org.junit.Assume.assumeTrue("样本文件不在，跳过量测", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val doc = DocBinary.open(cf) ?: error("解析失败")
        val emf = ArrayList<ByteArray>()
        doc.paragraphs.forEach { p -> p.spans.forEach { s ->
            val u = s.image ?: return@forEach
            if (u.startsWith("data:image/emf")) emf.add(Base64.getMimeDecoder().decode(u.substringAfter("base64,", "")))
        } }
        out.appendLine("emf count=${emf.size}")
        for ((i, b) in emf.withIndex()) {
            out.appendLine("#### EMF $i len=${b.size}")
            fun le(at: Int) = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
                ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
            out.appendLine("  rclBounds=${le(8)},${le(12)} ${le(16)},${le(20)}  size=${le(16) - le(8)}x${le(20) - le(12)}")
            out.appendLine("  rclFrame(0.01mm)=${le(24)},${le(28)} ${le(32)},${le(36)}  size=${le(32) - le(24)}x${le(36) - le(28)}")
            out.appendLine("  nPal=${le(40)} nPen=${le(44)}  recCount=${le(64)} bytes=${le(68)}")
            val o = EmfSvg.svg(b) ?: run { out.appendLine("  svg=null"); continue }
            val svg = o.svg
            out.appendLine("  elements=${o.elements} skipped=${o.skipped} texts=${o.texts.size}")
            out.appendLine("  viewBox=" + Regex("viewBox=\"([^\"]+)\"").find(svg)?.groupValues?.get(1))
            val px = ArrayList<Double>(); val py = ArrayList<Double>()
            Regex("<path\\b[^>]*d=\"([^\"]+)\"").findAll(svg).forEach { m ->
                val nums = Regex("-?\\d+(?:\\.\\d+)?").findAll(m.groupValues[1]).map { it.value.toDouble() }.toList()
                var k = 0
                while (k + 1 < nums.size) { px.add(nums[k]); py.add(nums[k + 1]); k += 2 }
            }
            Regex("<(rect|ellipse|line)\\b[^>]*>").findAll(svg).forEach { m ->
                fun a(n: String) = Regex("\\b$n=\"(-?[0-9.]+)\"").find(m.value)?.groupValues?.get(1)?.toDoubleOrNull()
                a("x")?.let { px.add(it) }; a("cx")?.let { px.add(it) }; a("x1")?.let { px.add(it) }; a("x2")?.let { px.add(it) }
                a("y")?.let { py.add(it) }; a("cy")?.let { py.add(it) }; a("y1")?.let { py.add(it) }; a("y2")?.let { py.add(it) }
            }
            val tx = ArrayList<Double>(); val ty = ArrayList<Double>(); val fs = ArrayList<Double>()
            Regex("<text\\b[^>]*>").findAll(svg).forEach { m ->
                Regex("\\bx=\"(-?[0-9.]+)\"").find(m.value)?.groupValues?.get(1)?.toDoubleOrNull()?.let { tx.add(it) }
                Regex("\\by=\"(-?[0-9.]+)\"").find(m.value)?.groupValues?.get(1)?.toDoubleOrNull()?.let { ty.add(it) }
                Regex("font-size=\"(-?[0-9.]+)\"").find(m.value)?.groupValues?.get(1)?.toDoubleOrNull()?.let { fs.add(it) }
            }
            fun ext(v: List<Double>) = if (v.isEmpty()) "空" else "${v.min()}..${v.max()} 跨度=${"%.1f".format(v.max() - v.min())}"
            out.appendLine("  图形 X ${ext(px)}")
            out.appendLine("  图形 Y ${ext(py)}")
            out.appendLine("  文字 X ${ext(tx)}")
            out.appendLine("  文字 Y ${ext(ty)}")
            out.appendLine("  字号 ${ext(fs)}")
            o.texts.take(16).forEach { out.appendLine("  txt $it") }
            out.appendLine("  svg 头 400: " + svg.take(400).replace("\n", " "))
        }
        File("../.scratch/fix1203/emfscale.txt").let { it.parentFile?.mkdirs(); it.writeText(out.toString()) }
        File(".scratch/fix1203/emfscale.txt").let { it.parentFile?.mkdirs(); it.writeText(out.toString()) }
    }
}
