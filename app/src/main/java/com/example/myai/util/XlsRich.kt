package com.example.myai.util

import com.example.myai.data.Attachment
import java.util.Base64

/**
 * 老式 .xls 的「单元格之外」：
 *  - 图片/图表快照在 Excel 的 OfficeArt 里，BIFF 的 MSODRAWINGGROUP(0x00EB)/MSODRAWING(0x00EC)
 *    记录按 8224 字节一节拆开、后面跟 CONTINUE(0x003C)。**必须把 CONTINUE 的 payload 拼回去再解析**，
 *    直接按字节扫 JPEG 会把每节 4 字节记录头拼进图像数据（实测：出图横向条纹、颜色错乱）。
 *  - 图表：BIFF 子流里 BOF(dt=0x20) 的数量即图表数；图表的可视化就是这些快照。
 *    按用户口径：图片类内容给模型看（图片附件），预览里图表以文字说明呈现。
 *  - EMF/WMF/DIB 这类非 JPEG/PNG 的 Blip：EMF/WMF 本链路不画（计数提示），DIB 转 PNG。
 */
object XlsRich {

    data class Result(val images: List<Attachment>, val notes: List<String>)

    private const val MAX_IMAGES = 20
    private const val MAX_TOTAL = 15 * 1024 * 1024
    private const val CHART_MARK = "（图表快照）"

    fun analyze(bytes: ByteArray, docName: String): Result {
        val streams = ArrayList<ByteArray>()
        runCatching {
            val cf = CompoundFile.open(bytes)
            for (n in listOf("Workbook", "Book")) cf.read(n)?.let { streams.add(it) }
        }
        if (streams.isEmpty()) streams.add(bytes)

        val images = ArrayList<Attachment>()
        val notes = ArrayList<String>()
        val seen = HashSet<String>()
        var chartCount = 0
        var vector = 0
        var total = 0L

        for (wb in streams) {
            chartCount += countChartSheets(wb)
            val blips = collectBlips(wb)
            outer@ for (blip in blips) {
                if (blip.data.isEmpty() || blip.mime.isBlank()) { vector += blip.vectorSkipped; continue }
                if (images.size >= MAX_IMAGES) { notes.add("表格内图片超过 $MAX_IMAGES 张，后面的没带"); break@outer }
                if (total + blip.data.size > MAX_TOTAL) { notes.add("表格内图片超过 15MB 上限，后面的没带"); break@outer }
                val key = blip.data.size.toString() + ":" + blip.data.firstOrNull() + ":" +
                    Base64.getEncoder().encodeToString(
                        blip.data.copyOfRange(0, minOf(16, blip.data.size))
                    )
                if (!seen.add(key)) continue
                total += blip.data.size
                vector += blip.vectorSkipped
                val no = images.size + 1
                val kind = if (chartCount > 0) CHART_MARK else ""
                images.add(
                    Attachment(
                        fileName = "$docName 图片$no$kind（Excel 内嵌）",
                        size = blip.data.size.toLong(),
                        isImage = true,
                        mediaType = blip.mime,
                        base64 = Base64.getEncoder().encodeToString(blip.data)
                    )
                )
            }
        }
        if (chartCount > 0) notes.add("表格里有 $chartCount 个图表，图表快照已作为图片发给模型（预览里按文字说明显示）")
        if (images.isNotEmpty()) notes.add("表格内图片 ${images.size} 张，已作为图片一起发给模型")
        if (vector > 0) notes.add("另有 $vector 个矢量图（EMF/WMF），本链路没画")
        return Result(images, notes)
    }

    /** 图表快照（给预览判断用；模型侧不区分，照常当图片发）。 */
    fun isChartSnapshot(a: Attachment): Boolean = a.fileName.contains(CHART_MARK)

    // ---- BIFF 记录 → Escher 流 ----

    private class Blip(val mime: String, val data: ByteArray, val vectorSkipped: Int)

    private fun countChartSheets(wb: ByteArray): Int {
        var i = 0
        var n = 0
        while (i + 4 <= wb.size) {
            val t = u16(wb, i)
            val len = u16(wb, i + 2)
            if (i + 4 + len > wb.size) break
            if (t == 0x0809 && len >= 4 && u16(wb, i + 6) == 0x0020) n++
            i += 4 + len
        }
        return n
    }

    /** 把 0x00EB/0x00EC 及其 CONTINUE 的 payload 拼成完整的 OfficeArt 流，然后走记录找 Blip。 */
    private fun collectBlips(wb: ByteArray): List<Blip> {
        val out = ArrayList<Blip>()
        val group = java.io.ByteArrayOutputStream()
        val drawing = java.io.ByteArrayOutputStream()
        var cur: java.io.ByteArrayOutputStream? = null
        var i = 0
        while (i + 4 <= wb.size) {
            val t = u16(wb, i)
            val len = u16(wb, i + 2)
            if (i + 4 + len > wb.size) break
            when (t) {
                0x00EB -> { cur = group; group.write(wb, i + 4, len) }
                0x00EC -> { cur = drawing; drawing.write(wb, i + 4, len) }
                0x003C -> cur?.write(wb, i + 4, len)
                else -> cur = null
            }
            i += 4 + len
        }
        for (buf in listOf(group, drawing)) {
            if (buf.size() > 0) walkOfficeArt(buf.toByteArray(), out)
        }
        return out
    }

    /** OfficeArt 记录树：容器（ver&0xF==0xF）进去递归，Blip 记录把 UID(16)+tag(1) 后面的数据取出来。 */
    private fun walkOfficeArt(b: ByteArray, out: MutableList<Blip>, from: Int = 0, to: Int = b.size) {
        var p = from
        while (p + 8 <= to) {
            val ver = u16(b, p)
            val type = u16(b, p + 2)
            val len = i32(b, p + 4)
            if (len < 0 || p + 8 + len > to) break
            val body = p + 8
            val end = body + len
            if ((ver and 0xF) == 0xF) {
                // 容器：payload 里继续是记录
                walkOfficeArt(b, out, body, end)
            } else if (type == 0xF007) {
                // BSE 不是普通容器：34 字节固定头 + 名称(cbName) + 2 字节保留 + 内嵌的 Blip 记录
                val cbName = if (body + 34 <= end) (b[body + 33].toInt() and 0xFF) else 0
                val nestedAt = body + 34 + cbName + 2
                if (nestedAt + 8 <= end) walkOfficeArt(b, out, nestedAt, end)
            } else if (type in 0xF018..0xF117) {
                var dataAt = -1
                var mime: String? = null
                // 常见布局：16 字节 UID + 1 字节 tag + 数据；有的文件 tag 位置不同，前 32 字节内找魔数
                for (k in body until minOf(end, body + 32)) {
                    if (k + 1 < end && (b[k].toInt() and 0xFF) == 0xFF && (b[k + 1].toInt() and 0xFF) == 0xD8) {
                        dataAt = k; mime = "image/jpeg"; break
                    }
                    if (k + 8 < end && (b[k].toInt() and 0xFF) == 0x89 && b[k + 1] == 0x50.toByte() &&
                        b[k + 2] == 0x4E.toByte() && b[k + 3] == 0x47.toByte()) {
                        dataAt = k; mime = "image/png"; break
                    }
                }
                if (dataAt >= 0 && mime != null && end - dataAt > 2048) {
                    out.add(Blip(mime, b.copyOfRange(dataAt, end), 0))
                } else if (type == 0xF01E) {
                    // DIB：转成 PNG
                    val dibAt = minOf(body + 17, end)
                    val dib = b.copyOfRange(dibAt, end)
                    val png = DibPng.png(dib, 0, dib.size)
                    if (png != null) {
                        val raw = Base64.getDecoder().decode(png.uri.substringAfter(','))
                        out.add(Blip("image/png", raw, 0))
                    } else {
                        out.add(Blip("", ByteArray(0), 1))
                    }
                } else {
                    // EMF/WMF/过小的图：计数提示，不出图
                    out.add(Blip("", ByteArray(0), 1))
                }
            }
            p = end
        }
    }

    private fun u16(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun i32(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
        ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
}