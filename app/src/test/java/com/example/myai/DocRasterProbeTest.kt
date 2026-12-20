package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO

/** 一次性探针：正确切出 Data 流里每一张 JPEG/PNG（按 JPEG 标记走，不是一路扫到 EOI），
 *  报出真实像素尺寸 + 它前面的 OfficeArt blip 记录头，确定照片的自然尺寸。 */
class DocRasterProbeTest {

    private fun u16(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 1 >= b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun i32(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 3 >= b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun hex(b: ByteArray, from: Int, n: Int): String =
        (maxOf(0, from) until minOf(b.size, from + n)).joinToString(" ") { "%02X".format(b[it]) }

    /** 按 JPEG 段结构走到真正的 EOI。 */
    private fun jpegEnd(b: ByteArray, start: Int): Int {
        var p = start + 2
        while (p + 4 < b.size) {
            if ((b[p].toInt() and 0xFF) != 0xFF) { p++; continue }
            val m = b[p + 1].toInt() and 0xFF
            when (m) {
                0xD9 -> return p + 2
                0x01, in 0xD0..0xD7 -> p += 2
                0xFF -> p += 1
                else -> {
                    val len = u16(b, p + 2)
                    if (m == 0xDA) {                       // SOS：后面是熵数据，扫下一个 0xFFxx
                        var q = p + 2 + len
                        while (q + 1 < b.size) {
                            if ((b[q].toInt() and 0xFF) == 0xFF && (b[q + 1].toInt() and 0xFF) != 0 &&
                                (b[q + 1].toInt() and 0xFF) !in 0xD0..0xD7
                            ) { p = q; break }
                            q++
                            if (q == p + 2 + len + 4_000_000) return q
                        }
                    } else p += 2 + len
                }
            }
        }
        return -1
    }

    private fun pngEnd(b: ByteArray, start: Int): Int {
        var q = start + 8
        while (q + 8 < b.size) {
            val len = i32(b, q)
            if (len < 0 || len > b.size) return -1
            val type = String(b, q + 4, 4, Charsets.ISO_8859_1)
            q += 12 + len
            if (type == "IEND") return q
        }
        return -1
    }

    @Test
    fun probe() {
        val cf = CompoundFile.open(File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\user-doc.doc").readBytes())!!
        val data = cf.read("Data")!!
        val sb = StringBuilder("Data size=${data.size}\n")
        var i = 0
        var n = 0
        while (i + 4 < data.size && n < 30) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = data[i + 1].toInt() and 0xFF
            val b2 = data[i + 2].toInt() and 0xFF
            val isJpeg = b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF
            val isPng = i + 8 < data.size && b0 == 0x89 && data[i + 1] == 'P'.code.toByte() &&
                data[i + 2] == 'N'.code.toByte() && data[i + 3] == 'G'.code.toByte()
            val end = if (isJpeg) jpegEnd(data, i) else if (isPng) pngEnd(data, i) else -1
            if (end > i + 1000) {
                n++
                val bytes = data.copyOfRange(i, end)
                var dims = "?"
                try {
                    val iis = ImageIO.createImageInputStream(ByteArrayInputStream(bytes))
                    val rr = iis?.let { x -> ImageIO.getImageReaders(x).let { if (it.hasNext()) it.next() else null } }
                    if (rr != null) { rr.setInput(iis); val i0 = rr.read(0); dims = "${i0.width}x${i0.height}" }
                } catch (e: Exception) { dims = "err ${e.message}" }
                sb.append("#$n ${if (isJpeg) "JPEG" else "PNG"} @Data+$i bytes=${end - i} px=$dims\n")
                sb.append("   blip hdr @-32: " + hex(data, i - 32, 32) + "\n")
                sb.append("   recType=-20=%04X -18=%04X  inst/len=%d\n".format(
                    u16(data, i - 20), u16(data, i - 18), i32(data, i - 16)))
                i = end
                continue
            }
            i++
        }
        // 所有 OfficeArt blip 记录头（0xF01A..0xF01D/0xF02A）
        sb.append("== blip record headers ==\n")
        for (p in 0 until data.size - 8) {
            val t = u16(data, p)
            if (t in 0xF018..0xF01D || t == 0xF02A) {
                val vi = u16(data, p - 2)
                sb.append("recType=%04X @Data+$p ver=${vi shr 12} inst=%d len=${i32(data, p + 2)}\n".format(t, vi and 0xFFF, i32(data, p + 2)))
            }
        }
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\raster.txt").writeText(sb.toString())
    }
}
