package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.EmfSvg
import com.example.myai.util.MetaText
import org.junit.Test
import java.io.File

/** 一次性探针：把图表 EMF 喂给 EmfSvg，输出 SVG，检查图例三色块（y≈269）在不在、填充色是什么。 */
class DocEmfLegendTest {

    private fun i32(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 3 >= b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    @Test
    fun probe() {
        val cf = CompoundFile.open(File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\user-doc.doc").readBytes())!!
        val data = cf.read("Data")!!
        val sb = StringBuilder()
        var blipStart = -1
        var i = 1
        while (i + 3 < data.size) {
            if ((data[i].toInt() and 0xFF) == 0x00 && (data[i + 1].toInt() and 0xFF) == 0xFE &&
                (data[i + 2].toInt() and 0xFF) == 0x78
            ) {
                val cand = MetaText.unpack(data.copyOfRange(maxOf(0, i - 32), minOf(data.size, i + 2_000_000)))
                if (cand != null && cand.size in 20_000..60_000 && i32(cand, 0) == 1 && i32(cand, 40) == 0x464D4520) {
                    blipStart = i - 32
                    break
                }
            }
            i++
        }
        sb.append("blipStart=$blipStart\n")
        if (blipStart < 0) { File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\emflegend.txt").writeText(sb.toString()); return }
        val blip = data.copyOfRange(blipStart, minOf(data.size, blipStart + 300_000))
        val out = EmfSvg.svg(blip)
        sb.append("svg=${out == null} len=${out?.svg?.length} skipped=${out?.skipped} texts=${out?.texts?.size}\n")
        val svg = out?.svg ?: ""
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\chart.svg").writeText(svg)
        // viewBox
        Regex("viewBox=\"([^\"]+)\"").find(svg)?.let { sb.append("viewBox=${it.groupValues[1]}\n") }
        // 所有元素按 y 排序，列出图例附近（y 260..285）
        Regex("<(path|rect|ellipse|polygon|circle|image)[^>]*>").findAll(svg).forEachIndexed { k, m ->
            val tag = m.value
            val ys = Regex("y=\"(-?[0-9.]+)\"").findAll(tag).map { it.groupValues[1].toDouble() }.toList()
            val dy = Regex("[Mm]\\s*([0-9.eE+-]+)[ ,]+([0-9.eE+-]+)").findAll(tag).map { it.groupValues[2].toDouble() }.toList()
            val yy = (ys + dy).minOrNull() ?: 999.0
            if (yy in 255.0..290.0) sb.append("  [$k] ${tag.take(230)}\n")
        }
        // 统计填充色出现次数
        Regex("fill=\"(#[0-9A-Fa-f]{6}|none)\"").findAll(svg).map { it.value }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(14)
            .forEach { (k, v) -> sb.append("  $k x$v\n") }
        sb.append("total elements=${Regex("<(path|rect|ellipse|polygon|circle|image|text)").findAll(svg).count()}\n")
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\emflegend.txt").writeText(sb.toString())
    }
}
