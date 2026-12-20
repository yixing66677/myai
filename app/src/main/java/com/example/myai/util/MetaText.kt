package com.example.myai.util

import java.util.zip.Inflater

/**
 * 图元文件（EMF/WMF）里的文字提取。
 *
 * 为什么要单独做：PowerPoint 97 的图表/公式存成一整张图元，**里面的文字只存在于图元记录里**，
 * 幻灯片正文一个字都没有。实测 37625.ppt 一份就有 21 个 EMF，光一个图表里就有 226 条
 * `EMR_EXTTEXTOUTW`——「1990 / Rupees / Costs per km / 1992 / 1996 / 1998」这些内容，
 * 不抠出来模型就看不到（用户原话「怎么总感觉内容少了很多」）。
 *
 * 图元 blip 的字节是**压缩**的：`00 FE` 压缩标志后**紧跟** deflate 流（没有额外的长度字段，
 * 未压缩尺寸在记录头的 bits 第 0 个 u32）。找标志必须校验后面是合法 zlib 头，否则文件里
 * 别处的 `00 FE` 会误判。
 */
object MetaText {

    /**
     * 一条文字：图元内部坐标（设备单位）+ 文本 + 外框宽高（0＝这条记录没给出可用的框）。
     * 调用方按 bounds 自己换算到页面。
     */
    data class Snippet(val x: Int, val y: Int, val text: String, val bw: Int = 0, val bh: Int = 0)

    private const val EMR_EXTTEXTOUTA = 83
    private const val EMR_EXTTEXTOUTW = 84
    private const val EMR_SMALLTEXTOUT = 108
    private const val EMR_TEXTOUT = 8

    /** 解压：原样返回（没压缩）或解出来的字节；失败返回 null。 */
    fun unpack(bytes: ByteArray): ByteArray? {
        var at = -1
        for (i in 0 until bytes.size - 3) {
            if ((bytes[i].toInt() and 0xFF) != 0x00 || (bytes[i + 1].toInt() and 0xFF) != 0xFE) continue
            val cmf = bytes[i + 2].toInt() and 0xFF
            val flg = bytes[i + 3].toInt() and 0xFF
            if (cmf != 0x78 || (cmf shl 8 or flg) % 31 != 0) continue
            at = i
            break
        }
        if (at < 0) return bytes
        val want = u32(bytes, 0)
        val out = ByteArray(if (want in 1..8_000_000) want else 8_000_000)
        val inf = Inflater()
        return try {
            inf.setInput(bytes, at + 2, bytes.size - at - 2)
            val got = inf.inflate(out)
            if (got <= 0) null else out.copyOf(got)
        } catch (e: Exception) {
            null
        } finally {
            inf.end()
        }
    }

    /**
     * 一张图元里的文字标签（去重、最多 24 条）。**正文通道和占位框都走这里**，
     * 两边措辞可以不同，但词条必须一致，不然回归没法核对「抠出来的字真在图上」。
     */
    fun labels(bytes: ByteArray): List<String> {
        val data = unpack(bytes) ?: return emptyList()
        return emf(data).map { it.text }.filter { it.isNotBlank() }.distinct().take(24)
    }

    /** EMF 记录顺序扫，只收文字记录；不是 EMF（头不对）返回空。 */
    fun emf(data: ByteArray): List<Snippet> {
        if (data.size < 88 || u32(data, 0) != 1) return emptyList()
        val hs = u32(data, 4)
        if (hs != 88 && hs != 108) return emptyList()
        val out = ArrayList<Snippet>()
        var pos = 0
        var guard = 0
        while (pos + 8 <= data.size && guard++ < 200_000) {
            val type = u32(data, pos)
            val size = u32(data, pos + 4)
            if (size < 8 || pos + size > data.size) break
            when (type) {
                EMR_EXTTEXTOUTW, EMR_EXTTEXTOUTA -> emrText(data, pos, size, type == EMR_EXTTEXTOUTW)?.let { out.add(it) }
                EMR_SMALLTEXTOUT -> smallText(data, pos, size)?.let { out.add(it) }
                EMR_TEXTOUT -> textOut(data, pos, size)?.let { out.add(it) }
                else -> Unit
            }
            pos += size
        }
        return out
    }

    /**
     * `EMR_EXTTEXTOUTA/W` 里的 EMRTEXT：`… nChars(4) offText(4) …` 然后文本。
     *
     * **位置**读 +8/+12 这两个有符号数：规范摆法（`ptlRef(8) eFormat(4) nCount(4) offDx(4)
     * rclFrame(16)`）在这里是文字锚点，实测摆法在这里是 `rclFrame` 的左上角——两种意思都指向
     * 该把字画在哪儿，且 +16/+20 在实测摆法下是右下角（框宽≈字数 × 框高≈字号，实测
     * 图表标题 74×18 装 4 个汉字、刻度 23×11 装 2 个）。旧代码从 +36/+40 取位置，那两格在
     * 实测文件上是 0 和一个字体号，于是 15 条标签全叠在同一点上（真机 p01 的糊字）。
     *
     * **计数/串偏移**有两套摆法，都试、以「能解出可打印文本」定胜负，解不出就跳过不编内容：
     *  - 实测：Word/PowerPoint 97 的图表 EMF 在记录头后多塞 32 字节，`nCount` 落在 +44、
     *    串偏移 +48（＝+76）、Dx 偏移 +72。按规范字面的 +20/+24 解这批文件会拿到负数长度。
     *  - 规范：`nCount` 在 +20、`offDx` 在 +24（相对 EMRTEXT 起点 = 记录 +8），串紧跟结构体在 +44。
     */
    private fun emrText(d: ByteArray, at: Int, size: Int, wide: Boolean): Snippet? {
        if (size < 44) return null
        val step = if (wide) 2 else 1
        val x = u32(d, at + 8)
        val y = u32(d, at + 12)
        val bw = u32(d, at + 16) - x
        val bh = u32(d, at + 20) - y
        val hasBox = bw in 1..4000 && bh in 1..4000
        for (base in intArrayOf(44, 20)) {
            if (base + 8 > size || at + base + 8 > d.size) continue
            val n = u32(d, at + base)
            if (n <= 0 || n > 4096) continue
            val off = u32(d, at + base + 4)
            // 串位置候选：字段直接给的偏移（实测摆法）／按规范 offDx 反推／规范固定 +44。
            for (so in intArrayOf(off, 8 + off - n * step, 44)) {
                if (so <= base + 8 || at + so + n * step > at + size || at + so + n * step > d.size) continue
                val s = if (wide) String(d, at + so, n * step, Charsets.UTF_16LE)
                else String(d, at + so, n, Charsets.ISO_8859_1)
                val t = clean(s)
                if (t.isEmpty() || t.any { it != '\n' && it.code < 0x20 }) continue
                return Snippet(x, y, t, if (hasBox) bw else 0, if (hasBox) bh else 0)
            }
        }
        return null
    }

    /**
     * `EMR_SMALLTEXTOUT`：nFlags(4) rclBox(16) ptRef(8) 然后 cbString(4) offString(4)。
     * nFlags 第 0 位＝16 位字符，第 1 位＝带 DX 数组。
     */
    private fun smallText(d: ByteArray, at: Int, size: Int): Snippet? {
        if (size < 48) return null
        val flags = u32(d, at + 8)
        val n = u32(d, at + 40)
        val off = u32(d, at + 44)
        if (n <= 0 || n > 4096 || off <= 0 || at + off + n * 2 > at + size || at + off + n * 2 > d.size) return null
        val wide = flags and 1 != 0
        val s = if (wide) String(d, at + off, n * 2, Charsets.UTF_16LE)
        else String(d, at + off, n, Charsets.ISO_8859_1)
        return Snippet(u32(d, at + 24), u32(d, at + 28), clean(s))
    }

    /**
     * `EMR_TEXTOUT`（[MS-EMF] 2.3.2.34）：`nLen(4) offString(4) offDx(4) rcl(16) ptRef(8) 文本`。
     * 按字段序，锚点在记录内 +36/+40、外框在 +20..+35（早先取的是 rcl 的右/下，字会整体偏一格的宽和高）。
     */
    private fun textOut(d: ByteArray, at: Int, size: Int): Snippet? {
        if (size < 44) return null
        val n = u32(d, at + 8)
        val off = u32(d, at + 12)
        if (n <= 0 || n > 4096 || off <= 0 || at + off + n > at + size || at + off + n > d.size) return null
        val t = clean(String(d, at + off, n, Charsets.ISO_8859_1))
        if (t.isEmpty()) return null
        val l = u32(d, at + 20)
        val tp = u32(d, at + 24)
        val bw = u32(d, at + 28) - l
        val bh = u32(d, at + 32) - tp
        val hasBox = bw in 1..4000 && bh in 1..4000
        return Snippet(u32(d, at + 36), u32(d, at + 40), t,
            if (hasBox) bw else 0, if (hasBox) bh else 0)
    }

    /** 图元里的行结束符是 \r，统一成换行；控制字符去掉，免得把模型提示词搅乱。 */
    private fun clean(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) when {
            ch == '\r' -> sb.append('\n')
            ch == '\n' || ch.code >= 0x20 -> sb.append(ch)
            else -> Unit
        }
        return sb.toString().trim()
    }

    private fun u32(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 4 > b.size) 0
        else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
}
