package com.example.myai.util

/**
 * MathType 写进 WMF 私有记录（fn=0x0626）里的 MTEF（"DSMT5"）：只取「读法」，不取几何。
 *
 * 为什么要它：MathType 给 PowerPoint 的那份 WMF 预览，文字锚点是退化的——实测 t.ppt 第 24
 * 页两个公式，括号和内容互相压字（「(_)」在 x=52、「Vehiclekms」在 x=154，而后者自己就有约
 * 1900 单位宽），第二个公式还把两个词连成一条「VehiclesUtilisation」。只照 WMF 自述画就得到
 * 一堆错位散字，怎么调都不像 WPS 的「(内容)·(内容)」。
 *
 * MTEF 的模板嵌套是位压缩编码，按字节边界扫会漂（实测会漂进选项区、把每个槽的第一个字母吃掉），
 * 所以这里只认两类**能稳定匹配**的记录：
 *   字符  00 02 00 <样式> <字符>；样式 0x82=直立（括号、下划线）、0x83=斜体（变量）、
 *         0x96=大定界符（把分式/内容包起来的那对括号——WMF 里本来就有这两条文字和位置，丢弃）
 *   点号  00 02 04 86 d7 00 b4 —— 公式中间那个「·」（0xb4，Symbol 编码的居中点）
 * 点号把公式切成左右两组，正好就是标准里的「(内容) · (内容)」；上下标/分子分母的**位置**继续
 * 用 WMF 自己的坐标（实测分子在上、分母在下、点号在中间，这些都是准的）。
 */
object MtefEq {

    /** 点号左边（如 "(Vehicle_kms)"）和右边（如 "Emissionskm" / "Utilisation"）。 */
    class Parts(val left: String, val right: String)

    private fun u8(d: ByteArray, i: Int): Int = if (i in 0 until d.size) d[i].toInt() and 0xFF else -1
    private fun u16(d: ByteArray, i: Int): Int = u8(d, i) or (u8(d, i + 1) shl 8)
    private fun u32(d: ByteArray, i: Int): Long =
        u8(d, i).toLong() or (u8(d, i + 1).toLong() shl 8) or
            (u8(d, i + 2).toLong() shl 16) or (u8(d, i + 3).toLong() shl 24)

    /**
     * 从整份 WMF 里取出 MathType 的 MTEF 载荷（私有记录 fn=0x0626，参数口径和 WmfSvg 一致：
     * 「u32 字数 + u16 动作码、参数从 +6 起」）。
     */
    fun payloads(wmf: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var pos = 18
        while (pos + 8 <= wmf.size) {
            val size = u32(wmf, pos).toInt() and 0xFFFF
            if (size < 3) break
            val fn = u16(wmf, pos + 4)
            val end = pos + 2 * size
            if (end <= pos || end > wmf.size) break
            if (fn == 0x0626 && end - (pos + 6) > 16) {
                val pl = wmf.copyOfRange(pos + 6, end)
                if (looksLikeMtef(pl)) out.add(pl)
            }
            pos = end
        }
        return out
    }

    fun looksLikeMtef(d: ByteArray): Boolean =
        String(d, Charsets.ISO_8859_1).contains("MathType") && chars(d).count { it.isLetterOrDigit() } >= 6

    /** 载荷里所有字符记录拼出来的串（探测与单测用）。 */
    fun chars(d: ByteArray): String = buildString {
        var i = 0
        while (i + 4 < d.size) {
            if (u8(d, i) == 0x00 && u8(d, i + 1) == 0x02 && u8(d, i + 2) == 0x00) {
                val st = u8(d, i + 3); val c = u8(d, i + 4)
                if (st == 0x82 || st == 0x83) { append(if (c == 0xB4) '·' else c.toChar()); i += 5; continue }
            }
            if (u8(d, i) == 0x00 && u8(d, i + 1) == 0x02 && u8(d, i + 2) == 0x04 &&
                u8(d, i + 3) == 0x86 && u8(d, i + 4) == 0xd7 && u8(d, i + 5) == 0x00 && u8(d, i + 6) == 0xb4) {
                append('·'); i += 7; continue
            }
            i++
        }
    }

    /** 按点号切成左右两组；解不出（没有点号、或左右都没内容）返回 null，上层就走原口径。 */
    fun parts(d: ByteArray): Parts? {
        val a = StringBuilder(); val b = StringBuilder()
        var seenDot = false
        var i = 0
        while (i + 4 < d.size) {
            if (u8(d, i) == 0x00 && u8(d, i + 1) == 0x02 && u8(d, i + 2) == 0x00) {
                val st = u8(d, i + 3); val c = u8(d, i + 4)
                // 大定界符（0x96）不收：WMF 里已经有它自己的文字和位置，重复加会多一对括号。
                if (st == 0x82 || st == 0x83) (if (seenDot) b else a).append(c.toChar())
                i += 5; continue
            }
            if (u8(d, i) == 0x00 && u8(d, i + 1) == 0x02 && u8(d, i + 2) == 0x04 &&
                u8(d, i + 3) == 0x86 && u8(d, i + 4) == 0xd7 && u8(d, i + 5) == 0x00 && u8(d, i + 6) == 0xb4) {
                seenDot = true; i += 7; continue
            }
            i++
        }
        if (!seenDot) return null
        return Parts(a.toString(), b.toString())
    }
}
