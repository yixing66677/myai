package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Test
import java.io.File

/** 一次性量测：把 Plcfspa（浮动对象锚点表）区域的字节摊开，确认 26 字节 FSPA 里 spid/尺寸在哪几个字节。 */
class DocFspaBytesTest {

    private val out = StringBuilder()

    @Test
    fun dump() {
        val f = File("../.scratch/fix1203/user-doc.doc")
        org.junit.Assume.assumeTrue("样本不在", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val wd = cf.read("WordDocument")!!
        val flags = u16(wd, 0x0A)
        val table = cf.read(if (((flags shr 9) and 1) == 1) "1Table" else "0Table")!!

        fun hex(from: Int, to: Int, per: Int = 16) {
            var i = from
            while (i < to) {
                val n = minOf(per, to - i)
                val h = (i until i + n).joinToString(" ") { "%02X".format(table[it]) }
                val a = (i until i + n).map { (table[it].toInt() and 0xFF).let { v -> if (v in 32..126) v.toChar() else '.' } }.joinToString("")
                out.appendLine("  %5d  %-48s %s".format(i, h, a))
                i += n
            }
        }
        out.appendLine("== 7100..7206 (Plcfspa?) ==")
        hex(7100, 7206)
        out.appendLine("CPs: " + (7118 until 7134 step 4).joinToString(" ") { i32(table, it).toString() })
        for (at in intArrayOf(7130, 7156)) {
            out.appendLine("entry@$at: i32s=" + ((at until at + 26 step 4).joinToString(" ") { i32(table, it).toString() }) +
                " i16s=" + ((at until at + 26 step 2).joinToString(" ") { s16(table, it).toString() }))
        }
        out.appendLine("== 2191..2300 (WSS) ==")
        hex(2191, 2300)
        out.appendLine("== 2295..2560 (drawing head) ==")
        hex(2295, 2560)
        out.appendLine("== 7040..7118 ==")
        hex(7040, 7118)
        File("../.scratch/fix1203/fspa.txt").let { it.parentFile?.mkdirs(); it.writeText(out.toString()) }
    }

    private fun u16(b: ByteArray, at: Int) = if (at + 2 > b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun s16(b: ByteArray, at: Int): Int {
        val v = u16(b, at); return if (v > 0x7FFF) v - 0x10000 else v
    }

    private fun i32(b: ByteArray, at: Int) = if (at + 4 > b.size) 0 else (b[at].toInt() and 0xFF) or
        ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
}
