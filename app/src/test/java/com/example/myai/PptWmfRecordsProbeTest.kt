package com.example.myai

import com.example.myai.util.MetaText
import java.io.File
import org.junit.Test

/**
 * 取证：把 t.ppt 第 24 页三个 WMF（两个公式 + 母版那张装饰图）的**每一条记录**都打出来。
 * 口径用 `u16 尺寸(字) + u16 保留 + u16 动作码，参数从 +6 起`——SETBKCOLOR 解出 0x00FFFFFF(白)、
 * SETTEXTALIGN 解出 0x19(TA_BASELINE|TA_CENTER)、CREATEFONTINDIRECT 解出 lfHeight=-732，
 * 三条都对得上，说明这个口径是对的。文字记录再附原始 hex，免得继续靠猜单/双字节。
 */
class PptWmfRecordsProbeTest {

    private fun u16(b: ByteArray, i: Int) =
        if (i + 1 < b.size) (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8) else -1

    @Test
    fun probe() {
        val dir = File("E:/AndroidProject/myai/.scratch/fix1203/wmf")
        val sb = StringBuilder()
        for (tag in listOf("f1", "f2", "grid")) {
            val f = File(dir, "wmf_$tag.bin")
            if (!f.isFile) continue
            val d = MetaText.unpack(f.readBytes()) ?: continue
            sb.append("== $tag size=" + d.size + "\n")
            var pos = 18
            var n = 0
            while (pos + 6 <= d.size && n < 400) {
                val size = u16(d, pos)
                val fn = u16(d, pos + 4)
                if (size < 3) { sb.append("  STOP size=$size @" + pos + "\n"); break }
                val end = pos + size * 2
                if (end > d.size) { sb.append("  STOP overflow @" + pos + "\n"); break }
                val a = pos + 6
                val words = ArrayList<String>()
                var i = a
                while (i + 1 < end && words.size < 16) { words.add(u16(d, i).toString()); i += 2 }
                sb.append("  r" + n + " @" + pos + " size=" + size + " fn=0x" +
                    Integer.toHexString(fn) + " w=[" + words.joinToString(" ") + "]\n")
                if (fn == 0x0A32 || fn == 0x0521 || fn == 0x0520 || fn == 0x0832) {
                    val bytes = d.copyOfRange(a, minOf(end, d.size))
                    sb.append("      hex=" + bytes.joinToString(" ") { "%02X".format(it) } + "\n")
                    sb.append("      asc=" + bytes.map { if (it.toInt() in 0x20..0x7E) it.toInt().toChar() else '.' }
                        .joinToString("") + "\n")
                }
                if (fn == 0) { sb.append("  EOF\n"); break }
                pos = end
                n++
            }
            sb.append("  walked=" + n + "\n")
        }
        File("E:/AndroidProject/myai/.scratch/fix1203/wmfrec.txt").writeText(sb.toString())
        println(sb)
    }
}
