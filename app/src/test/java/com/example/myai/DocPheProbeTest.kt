package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Test
import java.io.File

/** 一次性探针：遍历 PAPX 的 FKP 页，读每个段落后面的 PHE（图片提示），看照片的显示尺寸到底存在哪。 */
class DocPheProbeTest {

    private fun i16(b: ByteArray, at: Int): Int {
        val v = u16(b, at)
        return if (v >= 0x8000) v - 0x10000 else v
    }

    private fun u16(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 1 >= b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun i32(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 3 >= b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun hex(b: ByteArray, from: Int, n: Int): String =
        (maxOf(0, from) until minOf(b.size, from + n)).joinToString(" ") { "%02X".format(b[it]) }

    @Test
    fun probe() {
        val cf = CompoundFile.open(File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\user-doc.doc").readBytes())!!
        val wd = cf.read("WordDocument")!!
        val table = cf.read(if (u16(wd, 10) and 0x0200 != 0) "1Table" else "0Table")!!
        val sb = StringBuilder()
        val fc = i32(wd, 154 + 13 * 8)
        val lcb = i32(wd, 158 + 13 * 8)
        sb.append("plcfbtePapx fc=$fc lcb=$lcb\n")
        val n = (lcb - 4) / 8
        for (k in 0 until n) {
            val pageNo = i32(table, fc + (n + 1) * 4 + k * 4)
            val base = pageNo * 512
            if (base + 512 > wd.size) continue
            val page = wd.copyOfRange(base, base + 512)
            val crun = page[511].toInt() and 0xFF
            if (crun <= 0 || crun > 29) { sb.append("page $pageNo bad crun=$crun\n"); continue }
            val rgfc = IntArray(crun + 1) { i32(page, it * 4) }
            val bAt = (crun + 1) * 4
            sb.append("page $pageNo crun=$crun fc=${rgfc.toList()}\n")
            for (i in 0 until crun) {
                val b = page[bAt + i].toInt() and 0xFF
                if (b == 0) continue
                val off = b * 2
                val cb = page[off].toInt() and 0xFF
                val phe = if (cb == 0) off + 4 else off + 1 + cb
                val dya = i16(page, phe); val dxa = i16(page, phe + 2)
                val dyH = i16(page, phe + 4); val dxW = i16(page, phe + 6)
                if (dya != 0 || dxa != 0 || dyH != 0 || dxW != 0) {
                    sb.append("  run$i fc=${rgfc[i]}..${rgfc[i + 1]} cb=$cb phe@$phe  dya=$dya(${dya / 20.0}pt)" +
                        " dxa=$dxa(${dxa / 20.0}pt) dyHeight=$dyH dxWidth=$dxW\n")
                    sb.append("    PHE: " + hex(page, phe, 20) + "\n")
                }
            }
        }
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\phe.txt").writeText(sb.toString())
    }
}
