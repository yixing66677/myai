package com.example.myai

import com.example.myai.util.MetaText
import com.example.myai.util.WmfSvg
import java.io.File
import org.junit.Test

/** 探针：t.ppt 的三个压缩 WMF（两个公式 + 一个方格纸背景）本机重放结果。 */
class PptWmfProbeTest {

    @Test
    fun probe() {
        val dir = File("E:/AndroidProject/myai/.scratch/fix1203/wmf")
        val sb = StringBuilder()
        for (tag in listOf("f1", "f2", "grid")) {
            val f = File(dir, "wmf_$tag.bin")
            if (!f.isFile) { sb.append("MISSING $tag\n"); continue }
            val b = f.readBytes()
            val u = MetaText.unpack(b)
            sb.append("== $tag compressed=" + b.size + " unpacked=" + (u?.size ?: -1) + "\n")
            if (u != null) sb.append("  head=" + u.take(18).joinToString(" ") { "%02X".format(it) } + "\n")
            val o = runCatching { WmfSvg.svg(b) }.exceptionOrNull()
            if (o != null) { sb.append("  THROW " + o + "\n"); continue }
            val r = WmfSvg.svg(b)
            if (r == null) { sb.append("  WmfSvg -> null\n"); continue }
            sb.append("  elements=" + r.elements + " skipped=" + r.skipped +
                " box=" + r.box.joinToString(",") + " texts=" + r.texts.size +
                " svgLen=" + r.svg.length + "\n")
            File(dir, "wmf_$tag.svg").writeText(r.svg)
            r.texts.take(8).forEach { sb.append("  txt[" + it.text + "] x=" + it.x + " y=" + it.y + " size=" + it.size + "\n") }
        }
        File("E:/AndroidProject/myai/.scratch/fix1203/wmfprobe.txt").writeText(sb.toString())
        println(sb)
    }
}
