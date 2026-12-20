package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Test
import java.io.File

/**
 * 一次性量测：这份 doc 的 PlcSpa（浮动对象锚点表）到底在哪、有几条、每条的 spid/rcRect 是多少。
 * 目的：确认 3 个矢量形状（剪角矩形 1026 / 圆柱 1027 / 星形 1028）的真实尺寸在文件里到底有没有。
 */
class DocSpaProbeTest {

    private val out = StringBuilder()

    @Test
    fun dump() {
        val f = File("../.scratch/fix1203/user-doc.doc")
        org.junit.Assume.assumeTrue("样本文件不在，跳过量测", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val wd = cf.read("WordDocument")!!
        val flags = u16(wd, 0x0A)
        val table = cf.read(if (((flags shr 9) and 1) == 1) "1Table" else "0Table")!!

        // 1) RgFcLcb 里所有非零 (fc,lcb)
        out.appendLine("== RgFcLcb idx: fc/lcb (nonzero, lcb<200000) ==")
        for (idx in 0..140) {
            val fc = i32(wd, 154 + idx * 8); val lcb = i32(wd, 158 + idx * 8)
            if (fc != 0 || lcb != 0) out.appendLine("  idx=$idx fc=$fc lcb=$lcb")
        }

        // 2) 暴力找「FSPA(26B) + OfficeArt 0xF004 容器」的位置
        out.appendLine("== candidate FSPA@p (container at p+26) ==")
        val hits = ArrayList<Int>()
        var p = 0
        while (p + 34 <= table.size) {
            val vi = u16(table, p + 26); val type = u16(table, p + 28); val len = i32(table, p + 30)
            if ((vi and 0xF) == 0xF && type == 0xF004 && len in 8..200_000 && p + 26 + len <= table.size) {
                hits.add(p)
                val hex = (p until p + 26).joinToString(" ") { "%02X".format(table[it]) }
                out.appendLine("  FSPA@$p spid=${i32(table, p)} rect=(${i32(table, p + 4)},${i32(table, p + 8)}," +
                    "${i32(table, p + 12)},${i32(table, p + 16)}) i16rect=(${s16(table, p + 8)},${s16(table, p + 10)}," +
                    "${s16(table, p + 12)},${s16(table, p + 14)}) tail=${(p + 20 until p + 26).joinToString(".") { (table[it].toInt() and 0xFF).toString() }} contLen=$len")
                out.appendLine("      hex=$hex")
            }
            p++
        }
        out.appendLine("  hits=${hits.size}")

        // 3) 每个可能的 Plc 表起点：CP 数组升序 + 条目正好铺到表尾
        out.appendLine("== self-consistent plc scan (all fc,lcb from RgFcLcb) ==")
        for (idx in 0..140) {
            val fc = i32(wd, 154 + idx * 8); val lcb = i32(wd, 158 + idx * 8)
            if (fc <= 0 || lcb < 34 || fc + lcb > table.size) continue
            val end = fc + lcb
            for (n in 1..40) {
                val at0 = fc + (n + 1) * 4
                if (at0 + 26 > end) break
                var at = at0; var ok = true; var prev = -1
                for (i in 0..n) {
                    val cp = i32(table, fc + i * 4)
                    if (i > 0 && cp < prev) { ok = false; break }
                    prev = cp
                }
                if (!ok || prev < 0) continue
                val descs = ArrayList<String>()
                for (i in 0 until n) {
                    if (at + 34 > end) { ok = false; break }
                    val vi = u16(table, at + 26); val type = u16(table, at + 28); val len = i32(table, at + 30)
                    if ((vi and 0xF) != 0xF || type != 0xF004 || len < 8) { ok = false; break }
                    descs.add("cp=${i32(table, fc + i * 4)} spid=${i32(table, at)} " +
                        "rect=(${i32(table, at + 4)},${i32(table, at + 8)},${i32(table, at + 12)},${i32(table, at + 16)}) len=$len")
                    at += 26 + len
                    if (at > end) { ok = false; break }
                }
                if (!ok || at != end) continue
                out.appendLine("  idx=$idx fc=$fc lcb=$lcb n=$n OK")
                descs.forEach { out.appendLine("      $it") }
            }
        }

        File("../.scratch/fix1203/spa.txt").let {
            it.parentFile?.mkdirs(); it.writeText(out.toString())
        }
    }

    private fun u16(b: ByteArray, at: Int) = if (at + 2 > b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun s16(b: ByteArray, at: Int): Int {
        val v = u16(b, at); return if (v > 0x7FFF) v - 0x10000 else v
    }

    private fun i32(b: ByteArray, at: Int) = if (at + 4 > b.size) 0 else (b[at].toInt() and 0xFF) or
        ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
}
