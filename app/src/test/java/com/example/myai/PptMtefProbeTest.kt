package com.example.myai

import org.junit.Test
import java.io.File

/**
 * 把 WMF 里的私有记录（META_ESCAPE 一类）载荷完整 dump 出来：MathType 的分式/分组信息
 * 就在这些记录里（载荷 ASCII 能拼出 "MathType"）。只写文件不打印，秒级。
 */
class PptMtefProbeTest {
    private val root = "E:/AndroidProject/myai/.scratch/fix1203/"

    private fun le16(d: ByteArray, i: Int): Int = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8)
    private fun le32(d: ByteArray, i: Int): Long =
        (d[i].toLong() and 0xFF) or ((d[i + 1].toLong() and 0xFF) shl 8) or
            ((d[i + 2].toLong() and 0xFF) shl 16) or ((d[i + 3].toLong() and 0xFF) shl 24)

    @Test
    fun dumpPrivateRecords() {
        val sb = StringBuilder()
        for (name in listOf("wmf_f1.bin", "wmf_f2.bin", "wmf_grid.bin")) {
            val f = File(root + "wmf/" + name)
            if (!f.exists()) { sb.append("$name MISSING\n"); continue }
            val raw = f.readBytes()
            // wmf/*.bin 存的是 blip 原样（u32 长度 + zlib），要先按 APP 一样解包。
            val d = runCatching { com.example.myai.util.MetaText.unpack(raw) }.getOrNull() ?: raw
            sb.append("=== $name  len=${d.size}  head=" + hx(d, 0, 18) + "\n")
            var pos = 18
            var k = 0
            while (pos + 6 <= d.size) {
                val size = (le32(d, pos).toInt() and 0xFFFF)
                val fn = le16(d, pos + 4)
                if (size < 3) { sb.append("  r$k pos=$pos BAD size=$size -> stop\n"); break }
                val end = pos + 2 * size
                if (fn == 0x0636 || fn == 0x0626 || fn == 0x0620 || fn == 0x0638 || fn == 0x0613) {
                    sb.append("  r$k pos=$pos size=$size fn=0x" + fn.toString(16) +
                        " words=" + (size - 3) + "\n")
                    sb.append("      hex=" + hx(d, pos + 6, minOf(end, d.size) - pos - 6) + "\n")
                    sb.append("      asc=" + asc(d, pos + 6, minOf(end, d.size) - pos - 6) + "\n")
                }
                if (end <= pos) break
                pos = end
                k++
            }
            sb.append("  walked records=" + k + " endpos=" + pos + "\n")
        }
        File(root + "mtef.txt").writeText(sb.toString())
    }

    private fun hx(d: ByteArray, at: Int, n: Int): String {
        if (n <= 0) return ""
        val s = StringBuilder()
        var i = at
        val stop = minOf(at + n, d.size)
        while (i < stop) { s.append(Integer.toHexString(d[i].toInt() and 0xFF).padStart(2, '0')).append(' '); i++ }
        return s.toString().trim()
    }

    private fun asc(d: ByteArray, at: Int, n: Int): String {
        if (n <= 0) return ""
        val sb = StringBuilder()
        var i = at
        val stop = minOf(at + n, d.size)
        while (i < stop) {
            val c = d[i].toInt() and 0xFF
            sb.append(if (c in 32..126) c.toChar() else '.')
            i++
        }
        return sb.toString()
    }
}
