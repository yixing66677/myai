package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.DocBinary
import org.junit.Test
import java.io.File

/** 一次性探针：跑真实解析链路，打印每个图片字符的 picFc（CHPX 给的 PICF 偏移）和 PICF 解析结果。 */
class DocPicFcProbeTest {

    private fun u16(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 1 >= b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun i16(b: ByteArray, at: Int): Int {
        val v = u16(b, at)
        return if (v >= 0x8000) v - 0x10000 else v
    }

    private fun i32(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 3 >= b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun hex(b: ByteArray, from: Int, n: Int): String =
        (maxOf(0, from) until minOf(b.size, from + n)).joinToString(" ") { "%02X".format(b[it]) }

    @Test
    fun probe() {
        val bytes = File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\user-doc.doc").readBytes()
        val cf = CompoundFile.open(bytes)!!
        val d = DocBinary.open(cf)
        val sb = StringBuilder("parsed=${d != null}\n")
        DocBinary.picDebugLog.forEach { sb.append(it).append("\n") }
        val data = cf.read("Data")!!
        // 逐个 picFc 位置按两种基准解释：S=picFc 和 S=picFc-4
        DocBinary.picDebugLog.forEach { line ->
            val fc = Regex("picFc=(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
            if (fc <= 0 || fc >= data.size) return@forEach
            sb.append("picFc=$fc dump: " + hex(data, fc - 8, 80)).append("\n")
            for (s in listOf(fc, fc - 4, fc + 4)) {
                if (s < 0 || s + 40 > data.size) continue
                sb.append("   S=$s cbMac@S=${u16(data, s)} cbMac@S+4=${u16(data, s + 4)} " +
                    "S+26=${i16(data, s + 26)} S+28=${i16(data, s + 28)} S+30=${i16(data, s + 30)} S+32=${i16(data, s + 32)} " +
                    "i32@S=${i32(data, s)} i32@S-4=${i32(data, s - 4)}\n")
            }
        }
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\picfc.txt").writeText(sb.toString())
    }
}
