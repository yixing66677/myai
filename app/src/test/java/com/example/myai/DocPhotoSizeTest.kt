package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Test
import java.io.File

/** 一次性探针：屏蔽 JPEG 熵数据区间后搜 i16 twip 对；并 dump FSPA 原始字节，数清锚点条数。 */
class DocPhotoSizeTest {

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
        val data = cf.read("Data") ?: cf.read("Root Entry/Data") ?: ByteArray(0)
        val wd = cf.findAny("WordDocument", "Root Entry/WordDocument")?.let { cf.read(it) } ?: ByteArray(0)
        val table = cf.read(if (u16(wd, 10) and 0x0200 != 0) "1Table" else "0Table")
            ?: cf.read("Root Entry/1Table") ?: ByteArray(0)
        val sb = StringBuilder("streams=" + cf.listing() + "\n")

        // JPEG 熵数据区（会污染数值搜索）：blip 记录 3284 起，len=i32@3290
        val jLen = i32(data, 3290)
        val jLo = 3292; val jHi = 3292 + jLen
        sb.append("JPEG blip region Data@$jLo..$jHi (len=$jLen)\n")

        for ((tag, b) in listOf("Data" to data, "Table" to table, "Wd" to wd)) {
            var p = 0
            var hits = 0
            sb.append("== $tag ==\n")
            while (p + 4 < b.size && hits < 25) {
                val skip = tag == "Data" && p in jLo..jHi
                if (!skip) {
                    val a = i16(b, p); val c = i16(b, p + 2)
                    if (a in 3000..9000 && c in 2000..7000) {
                        val pt = a / 20.0
                        val r = a.toDouble() / c
                        if (pt in 260.0..330.0 && r in 1.33..1.40) {
                            hits++
                            sb.append("  $tag@$p  $a,$c = ${"%.1f".format(pt)}x${"%.1f".format(c / 20.0)}pt r=${"%.3f".format(r)}\n")
                            sb.append("    ctx-32: " + hex(b, maxOf(0, p - 32), 32) + "\n")
                            sb.append("    ctx+32: " + hex(b, p + 4, 32) + "\n")
                        }
                    }
                }
                p += 2
            }
            sb.append("  $tag hits=$hits\n")
        }

        // FSPA 原始（在 Table 流里，不是 Data！）
        val fcF = i32(wd, 154 + 40 * 8); val lcbF = i32(wd, 158 + 40 * 8)
        sb.append("== FSPA idx40 fc=$fcF lcb=$lcbF (table size=${table.size}) ==\n")
        sb.append(hex(table, fcF, lcbF)).append("\n")
        sb.append("as i32: " + (0 until lcbF / 4).map { i32(table, fcF + it * 4) }).append("\n")
        sb.append("as i16: " + (0 until lcbF / 2).map { i16(table, fcF + it * 2) }).append("\n")
        // 按 26 字节一条解 MsoFSPA
        for (e in 0 until 6) {
            val at = fcF + 4 + e * 26
            if (at + 26 > table.size) break
            val spid = i32(table, at + 2); val cp = i32(table, at + 6)
            val rc = (0 until 6).map { i16(table, at + 10 + it * 2) }
            sb.append("  fspa[$e] spid=$spid cp=$cp rect6=$rc  (w=${(rc[2] - rc[0]) / 20.0}pt h=${(rc[5] - rc[1]) / 20.0}pt)\n")
        }
        for (idx in listOf(38, 39, 40, 41, 42, 43, 44, 92, 93, 94)) {
            val f = i32(wd, 154 + idx * 8); val l = i32(wd, 158 + idx * 8)
            if (l in 1..200000) sb.append("FIB idx=$idx fc=$f lcb=$l head=" + hex(table, f, minOf(l, 48)) + "\n")
        }
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\photosize.txt").writeText(sb.toString())
    }
}
