package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.DocBinary
import org.junit.Test
import java.io.File

/**
 * 一次性量测：
 *  1) 正文 0x01（图片锚点）CHPX 的 sprmPFcnPic(0x6A03) 指向的 PICF 结构，看 rcCorner（图显示尺寸，twip）在不在；
 *  2) 用 LibreOffice 解出来的真实尺寸（twip）在 Table/Data 流里搜字节，定位浮动图形尺寸到底存在哪。
 */
class DocPicfProbeTest {

    private val out = StringBuilder()

    @Test
    fun dump() {
        val f = File("../.scratch/fix1203/user-doc.doc")
        org.junit.Assume.assumeTrue("样本文件不在，跳过量测", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val wd = cf.read("WordDocument")!!
        val flags = u16(wd, 0x0A)
        val table = cf.read(if (((flags shr 9) and 1) == 1) "1Table" else "0Table")!!
        val data = cf.read("Data")!!
        out.appendLine("table=${table.size} data=${data.size} ccpText=${i32(wd, 0x4C)}")

        // 1) 每个 0x01 锚点：CHP 里的 picFc（sprmPFcnPic），把 PICF 头 80 字节摊开
        val doc = DocBinary.open(cf)!!
        var seen = 0
        doc.paragraphs.forEachIndexed { pi, p ->
            p.spans.forEachIndexed { si, s ->
                if (s.image == null) return@forEachIndexed
                seen++
                out.appendLine("span p=$pi s=$si kind=${s.image!!.take(20)}")
            }
        }
        out.appendLine("image spans=$seen")

        // 直接在 CHPX 页里找 sprmPFcnPic 操作数（0x6A03 的 4 字节值 = Data 流里的 PICF 偏移）
        out.appendLine("== scan 0Table/Data for PICF via magic search ==")
        val picfOffsets = ArrayList<Int>()
        var i = 0
        while (i + 60 < data.size) {
            val cb = u16(data, i)
            if (cb == 40 || cb == 16) {
                val cch = u16(data, i + 38)
                val nameAt = i + 40 + 51
                val ok = cb == 40 && cch in 1..200 && nameAt + cch <= data.size &&
                    data[nameAt].toInt() == 0 && data[nameAt + 1].toInt() != 0
                if (ok) picfOffsets.add(i)
            }
            i++
        }
        out.appendLine("PICF candidates=${picfOffsets.size}")
        for (at in picfOffsets.take(20)) {
            val b = data
            fun i16(o: Int): Int {
                val v = u16(b, o); return if (v > 0x7FFF) v - 0x10000 else v
            }
            val fcPic = i32(b, at + 40 + 14)
            val corner = listOf(i16(at + 40 + 26), i16(at + 40 + 28), i16(at + 40 + 30), i16(at + 40 + 32))
            val impact = listOf(i16(at + 40 + 34), i16(at + 40 + 36), i16(at + 40 + 38), i16(at + 40 + 40))
            val magic = (fcPic until minOf(fcPic + 8, b.size)).joinToString(" ") { "%02X".format(b[it]) }
            out.appendLine("  PICF@$at cbHeader=${u16(b, at)} fComplex=${b[at + 8].toInt() and 0xFF} rmLeft=${i16(at + 12)} rmRight=${i16(at + 18)} " +
                "twipsX=${i32(b, at + 40)} twipsY=${i32(b, at + 44)} fcPic=$fcPic magic=[$magic] corner=$corner impact=$impact name=" +
                runCatching { String(b, at + 40 + 51, u16(b, at + 38), Charsets.UTF_16LE) }.getOrDefault("?"))
        }

        // 2) 真实尺寸（twip）在流里的位置：剪角矩形 5159x3194，圆柱 3374x4034，照片 5902x4332，
        //    流程图 8296x1482，思维导图 6099x6271，图表 7350x4455
        val targets = mapOf(
            "剪角w" to 5159, "剪角h" to 3194, "圆柱w" to 3374, "圆柱h" to 4034,
            "照片w" to 5902, "照片h" to 4332, "流程w" to 8296, "流程h" to 1482,
            "脑图w" to 6099, "脑图h" to 6271, "图表w" to 7350, "图表h" to 4455,
            "剪角x" to 2968, "剪角y" to 10382, "圆柱x" to -947, "圆柱y" to 9711
        )
        out.appendLine("== byte search for real sizes (twip) ==")
        for ((tag, v) in targets) {
            val needle = byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())
            for ((sname, s) in listOf("Table" to table, "Data" to data)) {
                val hits = ArrayList<Int>()
                var j = 0
                while (j + 2 <= s.size && hits.size < 8) {
                    if (s[j] == needle[0] && s[j + 1] == needle[1]) hits.add(j)
                    j++
                }
                out.appendLine("  $tag=$v ($sname) hits=${hits.take(8)}")
            }
        }

        File("../.scratch/fix1203/picf.txt").let {
            it.parentFile?.mkdirs(); it.writeText(out.toString())
        }
    }

    private fun u16(b: ByteArray, at: Int) = if (at + 2 > b.size || at < 0) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun i32(b: ByteArray, at: Int) = if (at + 4 > b.size || at < 0) 0 else (b[at].toInt() and 0xFF) or
        ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
}
