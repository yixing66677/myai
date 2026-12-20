package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.PptBinary
import org.junit.Test
import java.io.File

/** 探针：日期/页脚字符串到底存在 PPT 流的哪条记录里（打印命中点前面的记录头字节）。 */
class PptFooterStringsProbeTest {

    private fun idx(hay: ByteArray, ne: ByteArray): List<Int> {
        val out = ArrayList<Int>()
        var i = 0
        while (i + ne.size <= hay.size) {
            var j = 0
            while (j < ne.size && hay[i + j] == ne[j]) j++
            if (j == ne.size) { out.add(i); i += ne.size } else i++
        }
        return out
    }

    private fun asc(b: ByteArray, from: Int, to: Int) =
        (from until minOf(to, b.size)).joinToString("") { c ->
            val x = b[c].toInt() and 0xFF
            if (x in 32..126) x.toChar().toString() else "."
        }

    private fun hex(b: ByteArray, from: Int, to: Int) =
        (from until minOf(to, b.size)).joinToString(" ") { "%02x".format(b[it].toInt() and 0xFF) }

    @Test
    fun probe() {
        val cf = CompoundFile.open(File("E:/AndroidProject/myai/.scratch/fix1203/user/t.ppt").readBytes())
        val ppt = PptBinary.open(cf)!!
        val b = cf.read("PowerPoint Document") ?: ByteArray(0)
        val sb = StringBuilder()
        sb.append("streamBytes=" + b.size + "\n")
        for (n in listOf("August 2004", "Transport CDM", "Workshop", "26 August")) {
            for ((label, ne) in listOf(
                "latin" to n.toByteArray(Charsets.ISO_8859_1),
                "utf16" to n.toByteArray(Charsets.UTF_16LE)
            )) {
                val hits = idx(b, ne)
                sb.append("[$label] \"$n\" hits=${hits.size}\n")
                for (h in hits.take(8)) {
                    val f = maxOf(0, h - 24)
                    sb.append("  @" + h + " hdr=" + hex(b, f, h) + "\n    asc=" +
                        asc(b, f, minOf(b.size, h + ne.size + 30)) + "\n")
                }
            }
        }
        File("E:/AndroidProject/myai/.scratch/fix1203/footerstr.txt").writeText(sb.toString())
        println(sb)
    }
}
