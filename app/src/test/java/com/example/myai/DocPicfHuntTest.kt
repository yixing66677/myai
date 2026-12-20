package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Test
import java.io.File

/** 一次性探针：按 (w,h,1000,1000) 特征找 PICF 记录，确认结构边界和 fcPic 字段位置。 */
class DocPicfHuntTest {

    private fun u16(b: ByteArray, at: Int): Int =
        if (at >= 0 && at + 1 < b.size) (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) else 0

    private fun i16(b: ByteArray, at: Int): Int {
        val v = u16(b, at)
        return if (v >= 0x8000) v - 0x10000 else v
    }

    private fun i32(b: ByteArray, at: Int): Int =
        if (at >= 0 && at + 3 < b.size) (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24) else 0

    private fun hex(b: ByteArray, from: Int, n: Int): String =
        (maxOf(0, from) until minOf(b.size, from + n)).joinToString(" ") { "%02X".format(b[it]) }

    private val picfSizes = setOf(0x44, 0x4A, 0x4C, 0x68, 0x64, 0x74)

    @Test
    fun hunt() {
        val f = File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\user-doc.doc")
        val cf = CompoundFile.open(f.readBytes()) ?: return
        val data = cf.read("Data") ?: ByteArray(0)
        val table = cf.read("1Table") ?: ByteArray(0)
        val sb = StringBuilder()
        for ((tag, b) in listOf("Data" to data, "Table" to table)) {
            sb.append("== $tag size=${b.size} ==\n")
            // 结构签名：cbMac=68(0x44) 紧跟 cbHeader=100(0x64)，尺寸在 base+24/+26（i16，twip），再 +28/+30 = 1000,1000
            var q = 2
            while (q + 40 < b.size) {
                if (u16(b, q) in picfSizes && u16(b, q + 2) in 40..110) {
                    val i16s = (0 until 20).map { i16(b, q + it * 2) }
                    if (i16s.count { it in 1000..60000 } >= 2) {
                        sb.append("PICF@$q cbMac=${u16(b, q)} hdr=${u16(b, q + 2)} f0=" + i32(b, q - 4) +
                            " i16=" + i16s.take(16) + " pre=" + hex(b, q - 12, 12) + "\n")
                    }
                }
                q++
            }
            var p = 4
            var found = 0
            while (p + 8 < b.size && found < 40) {
                val w = i16(b, p); val h = i16(b, p + 2)
                if (w in 200..100000 && h in 100..100000 && u16(b, p + 4) == 1000 && u16(b, p + 6) == 1000) {
                    found++
                    sb.append("hit @$p  w=$w(${w / 20.0}pt) h=$h(${h / 20.0}pt)\n")
                    sb.append("   back64: " + hex(b, p - 64, 64) + "\n")
                    sb.append("   fwd 32: " + hex(b, p + 8, 32) + "\n")
                    // 猜结构起点：往前找 cbMac=0x4A/0x44
                    for (d in intArrayOf(24, 26, 28, 30, 32, 34, 36, 38, 40, 42, 44, 46, 48, 50, 52, 56, 60)) {
                        val cb = u16(b, p - d)
                        if (cb == 0x4A || cb == 0x44 || cb == 0x4C) sb.append("   cbMac=0x%02X at -%d (base=%d) fc@+14=%d fc@+18=%d\n".format(cb, d, p - d, i32(b, p - d + 14), i32(b, p - d + 18)))
                    }
                    p += 8
                } else p++
            }
            sb.append("total=$found\n")
        }
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\picfhunt.txt").writeText(sb.toString())
    }
}
