package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Test
import java.io.File

/** 一次性探针：在 Data/1Table 里定位每个图形的显示尺寸（twip 的 i16 成对值），看有没有可复用的结构。 */
class DocSizeHuntTest {

    private fun u16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun i16(b: ByteArray, at: Int): Int {
        val v = u16(b, at)
        return if (v >= 0x8000) v - 0x10000 else v
    }

    @Test
    fun hunt() {
        val f = File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\user-doc.doc")
        val cf = CompoundFile.open(f.readBytes()) ?: return
        val table = cf.read("1Table") ?: cf.read("0Table") ?: ByteArray(0)
        val data = cf.read("Data") ?: ByteArray(0)
        val sb = StringBuilder()
        // LibreOffice 给出的真实显示尺寸（pt）× 20 = twip
        val want = listOf(
            "图表" to (367.5 to 222.75), "照片" to (295.1 to 216.6), "流程" to (414.8 to 74.1),
            "脑图" to (303.75 to 313.5), "剪角" to (257.95 to 159.7), "圆柱" to (168.7 to 201.7)
        )
        for ((nm, wh) in want) {
            if (wh.first == 0.0) continue
            val w = Math.round(wh.first * 20).toInt(); val h = Math.round(wh.second * 20).toInt()
            for ((tag, b) in listOf("Data" to data, "Table" to table)) {
                val hits = ArrayList<Int>()
                for (p in 0 until b.size - 4) {
                    // 允许 ±2 twip 的换算误差，w/h 相邻存放（各自 i16 或 i32）
                    for (dv in intArrayOf(0, 2)) {
                        if (i16(b, p) in (w - 3)..(w + 3) && i16(b, p + 2 + dv) in (h - 3)..(h + 3)) { hits.add(p); break }
                        if (dv == 2 && i16(b, p) in (h - 3)..(h + 3) && i16(b, p + 2) in (w - 3)..(w + 3)) { hits.add(p); break }
                    }
                }
                sb.append("$nm ${w}x$h ($tag) n=${hits.size} hits=${hits.take(14)}\n")
                for (p in hits.take(4)) {
                    val from = maxOf(0, p - 12)
                    sb.append("   @" + p + " ctx=" + (from until minOf(b.size, p + 24)).joinToString(" ") { "%02X".format(b[it]) } + "\n")
                }
            }
        }
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\sizehunt.txt").writeText(sb.toString())
    }
}
