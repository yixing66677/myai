package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Test
import java.io.File

/** 一次性探针：照片是 1400x1027 像素（比例 1.3632），WPS 显示 291~295pt 宽。
 *  只要相邻两个数比例在 1.30~1.42，就把它按 twip / 1-6000in / i32像素 / i16 各种单位换算出来打印，看谁落在 280~310pt。 */
class DocRasterSizeHuntTest {

    private fun i32(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 3 >= b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun u16(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 1 >= b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun hex(b: ByteArray, from: Int, n: Int): String =
        (maxOf(0, from) until minOf(b.size, from + n)).joinToString(" ") { "%02X".format(b[it]) }

    private fun report(tag: String, stream: String, off: Int, w: Long, h: Long, bytes: ByteArray, sb: StringBuilder) {
        if (w <= 0 || h <= 0) return
        val r = w.toDouble() / h
        if (r !in 1.30..1.42) return
        val asTwip = w / 20.0
        val as6000 = w / 6000.0 * 72
        val asHimtr = w / 1440.0 * 72
        val asEmu = w / 914400.0 * 72
        val line = StringBuilder("$tag $stream@$off ${w}x$h ratio=${"%.4f".format(r)}")
        if (asTwip in 200.0..400.0) line.append("  twip->${"%.1f".format(asTwip)}x${"%.1f".format(h / 20.0)}pt")
        if (as6000 in 200.0..400.0) line.append("  6000ths->${"%.1f".format(as6000)}x${"%.1f".format(h / 6000.0 * 72)}pt")
        if (asHimtr in 200.0..400.0) line.append("  1/1440in->${"%.1f".format(asHimtr)}x${"%.1f".format(h / 1440.0 * 72)}pt")
        if (asEmu in 200.0..400.0) line.append("  EMU->${"%.1f".format(asEmu)}x${"%.1f".format(h / 914400.0 * 72)}pt")
        if (w in 200..600 && h in 150..450) line.append("  px96->${"%.1f".format(w * 0.75)}x${"%.1f".format(h * 0.75)}pt")
        if (line.toString().contains("->")) {
            sb.append(line).append("\n   hex: ").append(hex(bytes, maxOf(0, off - 8), 24)).append("\n")
        }
    }

    @Test
    fun hunt() {
        val cf = CompoundFile.open(File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\user-doc.doc").readBytes())!!
        val sb = StringBuilder()
        for (name in listOf("Data", "1Table", "0Table", "WordDocument")) {
            val b = cf.read(name) ?: continue
            for (p in 0 until b.size - 8) {
                report("i32", name, p, i32(b, p).toLong(), i32(b, p + 4).toLong(), b, sb)
                report("u16", name, p, u16(b, p).toLong(), u16(b, p + 2).toLong(), b, sb)
            }
        }
        sb.append("== JPEG blip header around Data+3288 ==\n")
        val d = cf.read("Data")!!
        sb.append(hex(d, 3160, 200)).append("\n")
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\rastersize.txt").writeText(sb.toString())
    }
}
