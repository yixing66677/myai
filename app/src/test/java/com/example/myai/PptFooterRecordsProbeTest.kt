package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.PptBinary
import org.junit.Test
import java.io.File

/**
 * 页脚记录族探针：列出 0x0FB0..0x0FC0 区间每种类型的记录数与解出来的文本，
 * 确定「26 August 2004」「Transport CDM Workshop」存在哪一类记录里，
 * 以及母版页脚占位符形状自带的文本是什么。
 */
class PptFooterRecordsProbeTest {
    @Test
    fun dump() {
        val path = """E:\AndroidProject\myai\.scratch\fix1203\user\t.ppt"""
        val cf = CompoundFile.open(File(path).readBytes())
        val ppt = PptBinary.open(cf)!!
        val cp = PptBinary.codepageOf(cf)
        val sb = StringBuilder()
        for (t in 0x0FB0..0x0FC0) {
            val rs = ppt.all(t)
            if (rs.isEmpty()) continue
            sb.append("== type 0x" + t.toString(16).uppercase() + " count=" + rs.size + "\n")
            for ((i, r) in rs.withIndex()) {
                val pl = ppt.payloadBytes(r)
                val u = runCatching { String(pl, Charsets.UTF_16LE) }.getOrDefault("?")
                val a = runCatching { String(pl, Charsets.ISO_8859_1) }.getOrDefault("?")
                sb.append("  [" + i + "] len=" + r.len +
                    " textOf=[" + runCatching { ppt.textOf(r, cp) }.getOrDefault("?").take(50) + "]" +
                    " utf16=[" + u.replace("\n", "\\n").take(50) + "]" +
                    " latin=[" + a.replace("\n", "\\n").take(50) + "]\n")
                if (i >= 11) break
            }
        }
        val pg = ppt.pages(cp)[23]
        val ms = ppt.escherShapes(ppt.masterOf(pg))
        for (sp in ms) if (sp.phType in 2..4) {
            sb.append("SLOT ph=" + sp.phType + " rect=" + sp.boundsUnits().joinToString(",") +
                " inline=[" + ppt.textOf(sp.rec, cp).replace("\n", "\\n") + "]\n")
        }
        File("""E:\AndroidProject\myai\.scratch\fix1203\footerrec.txt""").writeText(sb.toString())
    }
}
