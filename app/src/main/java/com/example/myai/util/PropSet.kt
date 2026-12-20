package com.example.myai.util

/**
 * [MS-PROPSET] 属性集流（名字是一个 0x05 字节 + SummaryInformation / DocumentSummaryInformation）
 * 的只读解析，也就是 OLE 文档的元数据：作者、标题、字数、幻灯片数、代码页。
 *
 * 之所以为一个代码页写整段解析器：老式 Office 的 8 位文本（.ppt 的 TextBytesAtom、.doc 的压缩片）
 * 是按代码页存的 ANSI，代码页猜错就整篇乱码。
 *
 * 段内布局（实测与规范一致）：大小(4) + 属性个数(4) + 每条 (ID(4) + 段内偏移(4))，
 * 值本身前面再带 4 字节 VT 类型。自定义属性段（FMTID 第 16 字节是 0x05）改用
 * 「代码页 + ID 数组 + 偏移数组」的平行布局，本类跳过它，不套错口径。
 */
class PropSet private constructor(
    val ints: Map<Int, Int>,
    val strings: Map<Int, String>
) {

    /**
     * PIDSI_CODEPAGE(1)：ANSI 文本的属性代码页，1252/936 这类。拿不到（或存的是 -535 这种
     * 缺省值占位）就返回 0，由调用方按 windows-1252 兜底。
     * 注意 2 号属性是标题不是代码页——POI 的 SummaryInformation 表里 CODEPAGE_IX=1、TITLE_IX=2，
     * 是拿 10 份真 .ppt 的属性段实测出来的（1 号全是 1252/936 一类的值）。
     */
    val codepage: Int get() = (ints[1] ?: 0).takeIf { it in 1..0xFFFF } ?: 0

    /** 2=标题 3=主题 4=作者 5=关键词 6=备注 8=最后修改者 9=修订号。 */
    val title: String? get() = strings[2]
    val subject: String? get() = strings[3]
    val author: String? get() = strings[4]
    val keywords: String? get() = strings[5]
    val comments: String? get() = strings[6]
    val lastAuthor: String? get() = strings[8]

    fun str(id: Int): String? = strings[id]

    fun int(id: Int): Int? = ints[id]

    companion object {
        private const val VT_I2 = 2
        private const val VT_I4 = 3
        private const val VT_ERROR = 10
        private const val VT_BOOL = 11
        private const val VT_LPSTR = 30
        private const val VT_LPWSTR = 31

        fun read(cf: CompoundFile, vararg names: String): PropSet? {
            val e = cf.findAny(*names) ?: return null
            return of(cf.read(e))
        }

        fun of(b: ByteArray?): PropSet? {
            if (b == null || b.size < 64 || le16(b, 0) != 0xFFFE) return null
            val nsets = le32(b, 24)
            if (nsets !in 1..8) return null
            val ints = HashMap<Int, Int>()
            val pending = ArrayList<IntArray>()   // 每项：属性 ID、VT 类型、值起点
            var codepage = 0
            for (k in 0 until nsets) {
                val at = 28 + k * 20
                if (at + 20 > b.size) break
                if (b[at + 15].toInt() and 0xFF == 0x05) continue
                val off = le32(b, at + 16)
                if (off !in 8 until b.size) continue
                val size = le32(b, off)
                val np = le32(b, off + 4)
                if (size < 8 || off + size > b.size) continue
                if (np !in 1..256 || off + 8 + np * 8 > off + size) continue
                for (j in 0 until np) {
                    val eAt = off + 8 + j * 8
                    val id = le32(b, eAt)
                    val po = le32(b, eAt + 4)
                    if (id < 1 || po !in 8..size) continue
                    val vAt = off + po
                    if (vAt + 8 > off + size) continue
                    val type = le32(b, vAt)
                    when (type) {
                        VT_I4, VT_ERROR -> ints[id] = le32(b, vAt + 4)
                        VT_I2 -> ints[id] = if (le16(b, vAt + 4) > 0x7FFF) le16(b, vAt + 4) - 0x10000 else le16(b, vAt + 4)
                        VT_BOOL -> ints[id] = if (le16(b, vAt + 4) != 0) 1 else 0
                        else -> pending.add(intArrayOf(id, type, vAt))
                    }
                    if (id == 1 && type == VT_I4) codepage = le32(b, vAt + 4)
                }
            }
            // 字符串属性要按代码页解，所以等代码页到手后第二遍再读。
            val cs = charsetFor(codepage)
            val strings = HashMap<Int, String>()
            for (p in pending) {
                val vAt = p[2]
                when (p[1]) {
                    VT_LPSTR -> {
                        val n = le32(b, vAt + 4)
                        if (n in 0 until b.size - vAt - 4) strings[p[0]] = clean(String(b, vAt + 8, n, cs))
                    }
                    VT_LPWSTR -> {
                        val n = le32(b, vAt + 4)
                        if (n in 0 until (b.size - vAt - 4) / 2)
                            strings[p[0]] = clean(String(b, vAt + 8, n * 2, Charsets.UTF_16LE))
                    }
                }
            }
            return PropSet(ints, strings)
        }

        /** 属性值常带尾随 NUL 与空白，统一掐掉。 */
        private fun clean(s: String): String = s.substringBefore("\u0000").trim()

        fun charsetFor(codepage: Int): java.nio.charset.Charset {
            val name = when (codepage) {
                936, 20936 -> "GBK"
                52936, 950 -> "Big5"
                932 -> "Shift_JIS"
                949 -> "KS_C_5601-1987"
                1250, 1251, 1252, 1253, 1254, 1255, 1256, 1257 -> "windows-$codepage"
                else -> "windows-1252"
            }
            return try {
                java.nio.charset.Charset.forName(name)
            } catch (_: Exception) {
                Charsets.ISO_8859_1
            }
        }

        private fun le16(b: ByteArray, at: Int): Int =
            (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

        private fun le32(b: ByteArray, at: Int): Int =
            (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
                ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
    }
}
