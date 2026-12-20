package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Test
import java.io.File

/** 一次性探针：按 PICF 头（cbMac=68/74/76 + cbHeader=100）找齐所有 PICF，逐字段 dump，
 *  特别找 i16 对 = 1400/1027（照片自然像素），确认位图版 PICF 的显示尺寸字段在哪。 */
class DocPicfStructTest {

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

    @Test
    fun probe() {
        val cf = CompoundFile.open(File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\user-doc.doc").readBytes())!!
        val data = cf.read("Data")!!
        val wd0 = cf.read("WordDocument")!!
        val table = cf.read(if (u16(wd0, 10) and 0x0200 != 0) "1Table" else "0Table")!!
        val wd = wd0
        val sb = StringBuilder()

        // 1) 所有 PICF 头签名
        for ((tag, b) in listOf("Data" to data, "Table" to table, "Wd" to wd)) {
            var p = 0
            while (p + 6 < b.size) {
                val cb = u16(b, p)
                if ((cb == 68 || cb == 74 || cb == 76 || cb == 104) && u16(b, p + 2) in 40..110) {
                    val iType = u16(b, p + 2)
                    val iFormat = u16(b, p + 4)
                    val cbHeader = u16(b, p + 6)
                    sb.append("PICF $tag@$p cbMac=$cb iType=$iType iFormat=$iFormat cbHeader=$cbHeader\n")
                    sb.append("   i16[]: " + (0 until 34).map { i16(b, p + it * 2) } + "\n")
                    sb.append("   i32[]: " + (0 until 18).map { i32(b, p + it * 4) } + "\n")
                    sb.append("   raw: " + hex(b, p, 80) + "\n")
                    p += 4
                } else p++
            }
        }

        // 2) 直接找自然像素 1400x1027（两种顺序）
        sb.append("== magic pairs 1400/1027 ==\n")
        for ((tag, b) in listOf("Data" to data, "Table" to table)) {
            var p = 0
            while (p + 4 < b.size) {
                val a = i16(b, p); val c = i16(b, p + 2)
                if ((a == 1400 && c == 1027) || (a == 1027 && c == 1400)) {
                    sb.append("  $tag@$p  $a,$c  ctx=" + hex(b, maxOf(0, p - 24), 56) + "\n")
                }
                p += 2
            }
        }
        // 3) 1/6000 英寸的 goal 尺寸：比例对上照片，且折算成 250~350pt
        sb.append("== goal pairs (1/6000in) ==\n")
        for ((tag, b) in listOf("Data" to data, "Table" to table)) {
            var p = 0
            var hits = 0
            while (p + 8 < b.size && hits < 30) {
                val a = i32(b, p); val c = i32(b, p + 4)
                if (a in 1000..2_000_000 && c in 1000..2_000_000) {
                    val pt = a / 6000.0 * 72
                    val r = a.toDouble() / c
                    if (pt in 240.0..360.0 && r in 1.33..1.40) {
                        hits++
                        sb.append("  $tag@$p  $a,$c = ${pt.round2()}x${(c / 6000.0 * 72).round2()}pt ctx=" +
                            hex(b, maxOf(0, p - 32), 72) + "\n")
                    }
                }
                p += 2
            }
            sb.append("  $tag hits=$hits\n")
        }
        // 4) i16 的 twip 对：折算 240~360pt，且长宽比对上照片
        sb.append("== twip i16 pairs ==\n")
        for ((tag, b) in listOf("Data" to data, "Table" to table, "Wd" to wd)) {
            var p = 0
            var hits = 0
            while (p + 4 < b.size && hits < 40) {
                val a = i16(b, p); val c = i16(b, p + 2)
                if (a in 4000..8000 && c in 3000..6000) {
                    val pt = a / 20.0
                    val r = a.toDouble() / c
                    if (pt in 250.0..350.0 && r in 1.30..1.42) {
                        hits++
                        sb.append("  $tag@$p  $a,$c = ${pt.round2()}x${(c / 20.0).round2()}pt r=${"%.3f".format(r)} ctx=" +
                            hex(b, maxOf(0, p - 32), 80) + "\n")
                    }
                }
                p += 2
            }
            sb.append("  $tag twip-hits=$hits\n")
        }
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\picfstruct.txt").writeText(sb.toString())
    }

    private fun Double.round2(): String = String.format("%.1f", this)
}
