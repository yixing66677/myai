package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Test
import java.io.File

/** 一次性探针：2908（图表 fcPic）出现在哪些流/偏移，照片的 3284 是否也在同一结构里，
 *  借此定位照片的 PICF 或等效尺寸字段。 */
class DocPicPointerTest {

    private fun u16(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 1 >= b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun i16(b: ByteArray, at: Int): Int {
        val v = u16(b, at)
        return if (v >= 0x8000) v - 0x10000 else v
    }

    private fun i32(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 3 >= b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun hex(b: ByteArray, from: Int, n: Int): String =
        (maxOf(0, from) until minOf(b.size, from + n)).joinToString(" ") { "%02X".format(b[it]) }

    private fun find(tag: String, b: ByteArray, want: Int, sb: StringBuilder, ctx: Int = 48) {
        var p = 0
        while (p + 4 < b.size) {
            if (i32(b, p) == want) {
                sb.append("  $tag@$p == $want   ctx: " + hex(b, maxOf(0, p - ctx), ctx * 2) + "\n")
            }
            p += 4
        }
    }

    @Test
    fun probe() {
        val cf = CompoundFile.open(File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\user-doc.doc").readBytes())!!
        val wd = cf.read("WordDocument")!!
        val table = cf.read("0Table") ?: cf.read("1Table") ?: ByteArray(0)
        val data = cf.read("Data")!!
        val sb = StringBuilder("wd=${wd.size} table=${table.size} data=${data.size}\n")

        // JPEG blip 记录起点（PICF 里 fcPic 的值应该等于它）
        val jLen = i32(data, 3290)
        sb.append("JPEG blip rec=3284 data=3292 len=$jLen  EMF blip@2908\n")
        for (want in listOf(2908, 3284, 3292, 3296, 3311, 1636194, 1636200, 1643963)) {
            sb.append("== looking for $want ==\n")
            find("Wd", wd, want, sb)
            find("Tab", table, want, sb)
            find("Data", data, want, sb, 40)
        }
        // PICF：cbMac=68 + cbHdr 40..110，宽高在 +22/+24（twip），缩放 +28/+30
        sb.append("== all PICF blocks in Data ==\n")
        var q = 4
        var cnt = 0
        while (q + 68 < data.size && cnt < 12) {
            if (u16(data, q) == 68 && u16(data, q + 2) in 40..110 && i16(data, q + 28) == 1000 && i16(data, q + 30) == 1000) {
                cnt++
                val fc = i32(data, q - 4)
                sb.append("PICF@Data+$q fcPic=$fc cbHdr=${u16(data, q + 2)} size=${i16(data, q + 22)}x${i16(data, q + 24)}" +
                    " = ${i16(data, q + 22) / 20.0}x${i16(data, q + 24) / 20.0}pt\n")
                sb.append("   full: " + hex(data, q - 4, 88) + "\n")
            }
            q += 4
        }
        // 宽松版：任何 cbMac=68 的块都 dump，看位图版 PICF 到底长什么样
        sb.append("== loose cbMac=68 blocks ==\n")
        q = 4; cnt = 0
        while (q + 68 < data.size && cnt < 20) {
            if (u16(data, q) == 68 && u16(data, q + 2) in 40..110) {
                cnt++
                sb.append("loose@Data+$q fcPic=${i32(data, q - 4)} hdr=${u16(data, q + 2)} i16@22..34=" +
                    (22..34 step 2).map { i16(data, q + it) } + "\n")
            }
            q += 2
        }
        sb.append("loose cnt=$cnt\n")
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\picptr.txt").writeText(sb.toString())
    }
}
