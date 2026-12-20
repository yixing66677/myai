package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Test
import java.io.File

/** 一次性探针：走一遍绘图表（OfficeArt）记录树，重点看 BLIP 附近的 PIXL/PIXS 尺寸记录。 */
class DocDrawTreeTest {

    private fun u16(b: ByteArray, at: Int): Int =
        if (at + 1 < b.size) (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) else 0

    private fun i32(b: ByteArray, at: Int): Int =
        if (at + 3 < b.size) (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24) else 0

    private val containers = setOf(0xF000, 0xF001, 0xF002, 0xF003, 0xF004, 0xF006, 0xF008, 0xF134, 0xF135, 0xF13E)

    private fun recs(b: ByteArray, from: Int, to: Int, depth: Int, sb: StringBuilder) {
        var i = from
        var guard = 0
        while (i + 8 <= to && guard++ < 400) {
            val vi = u16(b, i); val type = u16(b, i + 2); val len = i32(b, i + 4)
            if (len < 0 || len > 4_000_000 || i + 8 + len > to) {
                sb.append("  ".repeat(depth) + "?off=$i vi=$vi rt=0x%04X len=%d\n".format(type, len))
                var jump = -1
                for (k in 1..12) if (i + k + 8 <= to && u16(b, i + k + 2) in setOf(0xF002, 0xF003, 0xF004)) { jump = i + k; break }
                if (jump < 0) return
                i = jump
            }
            val body = i + 8
            val nm = when (type) {
                0xF000 -> "DGG?"; 0xF001 -> "BStore?"; 0xF002 -> "DG?"; 0xF003 -> "Spgr?"
                0xF004 -> "Sp"; 0xF005 -> "Folding"; 0xF006 -> "RegroupId"
                0xF007 -> "BlipJPG"; 0xF008 -> "FDG"; 0xF009 -> "FSP"; 0xF00A -> "SPGR"
                0xF00B -> "SpData/Client"; 0xF00C -> "DGG?"; 0xF00D -> "BSE?"; 0xF00E -> "PIXL"
                0xF010 -> "Split"; 0xF011 -> "BlipEMF"; 0xF012 -> "BlipWMF"; 0xF013 -> "BlipPICT"
                0xF01A -> "Emf"; 0xF01B -> "Wmf"; 0xF01C -> "Pict"; 0xF01D -> "Jpeg"; 0xF01E -> "Png"; 0xF01F -> "Dib"
                0xF111 -> "PIXB"; 0xF112 -> "PIXS"; 0xF113 -> "IPIDREF"; 0xF114 -> "IPByte"
                0xF116 -> "FSPTRUNC"; 0xF118 -> "BStore"; 0xF120 -> "OPT-alias"; 0xF122 -> "OPT-pair"
                else -> "rt=0x%04X".format(type)
            }
            sb.append("  ".repeat(depth) + "off=$body ins=0x%04X %s len=%d".format(vi, nm, len))
            if (type == 0xF009 && len >= 14) {
                val spid = i32(b, body); val flags = u16(b, body + 4)
                val c1 = i32(b, body + 10); val c2 = i32(b, body + 14)
                val c3 = if (body + 18 + 4 <= to) i32(b, body + 18) else 0
                val c4 = if (body + 22 + 4 <= to) i32(b, body + 22) else 0
                sb.append(" spid=$spid flags=$flags custom=[$c1,$c2,$c3,$c4]")
            }
            if ((type == 0xF00E || type == 0xF112) && len >= 2) {
                val n = u16(b, body)
                sb.append(" c=$n:")
                for (k in 0 until minOf(n, 4)) sb.append(" (%d,%d)".format(i32(b, body + 2 + k * 8), i32(b, body + 6 + k * 8)))
            }
            if (type == 0xF111 && len >= 4) sb.append(" cbBackup=${i32(b, body)}")
            if (type == 0xF00A || type == 0xF00B) {
                var p = body; val end = body + len; var cnt = 0
                while (p + 4 <= end && cnt++ < 40) {
                    val foot = u16(b, p); val cb = u16(b, p + 2) shr 2
                    if (cb < 0 || p + 4 + cb > end) break
                    val id = foot and 0x3FFF
                    val complex = (foot and 0x8000) != 0
                    val v = if (cb >= 4) i32(b, p + 4) else if (cb == 2) u16(b, p + 4) else 0
                    sb.append("\n" + "  ".repeat(depth + 1) + "opt 0x%03X cb=%d%s v=%d".format(id, cb, if (complex) "*" else "", v))
                    if (complex && id == 0x01D0 && cb >= 8) {
                        sb.append(" ->rgb=(${-i32(b, p + 4)},${-i32(b, p + 8)},${-i32(b, p + 12)})")
                    }
                    p += 4 + maxOf(cb, 2)
                }
            }
            if (len > 0 && (type == 0xF007 || type == 0xF01A || type == 0xF01B || type == 0xF01D || type == 0xF01E)) {
                val cb = i32(b, body + 16)
                sb.append("\n" + "  ".repeat(depth + 1) + "BLIP cb=$cb head=" +
                    (0 until minOf(len, 34)).joinToString(" ") { "%02X".format(b[body + it]) })
            }
            sb.append("\n")
            if (type in containers) recs(b, body, body + len, depth + 1, sb)
            i += 8 + len
        }
    }

    @Test
    fun dump() {
        val f = File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\user-doc.doc")
        val cf = CompoundFile.open(f.readBytes()) ?: return
        val table = cf.read("1Table") ?: cf.read("0Table") ?: ByteArray(0)
        val data = cf.read("Data") ?: ByteArray(0)
        val sb = StringBuilder()
        sb.append("== DATA head 0..320 ==\n")
        var o = 0
        while (o < minOf(320, data.size)) {
            val n = minOf(16, data.size - o)
            sb.append("%5d  ".format(o) + (0 until n).joinToString(" ") { "%02X".format(data[o + it]) } +
                "  " + (0 until n).joinToString("") { val c = data[o + it].toInt() and 0xFF; if (c in 32..126) c.toChar().toString() else "." } + "\n")
            o += 16
        }
        sb.append("\n== TABLE 2295..7118 ==\n")
        recs(table, 2295, minOf(7118, table.size), 0, sb)
        sb.append("\n== DATA 0..4000 ==\n")
        recs(data, 0, minOf(data.size, 4000), 0, sb)
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\draw.txt").writeText(sb.toString())
    }
}
