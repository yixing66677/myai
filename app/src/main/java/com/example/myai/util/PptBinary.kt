package com.example.myai.util

/**
 * [MS-PPT] 二进制演示文稿（.ppt）的只读记录树。
 *
 * 正文都在 `PowerPoint Document` 这条流里，格式是一串 TLV：8 字节头 =
 * `ver(4) | instance(12) | recType(16)` + `recLen(32)`，`ver == 0xF` 的是容器（里面接着嵌子记录），
 * 其余是叶子原子。容器/原子靠这两个维度区分，没有别的标志位。
 *
 * 这一层只负责「把记录树完整展开并交出原始字节」，语义（哪张片子、哪 shapes、字号颜色）留给上层，
 * 因为坏文件里长度字段不可信——所有边界都在这个类里掐死，越界即停而不是一路读到流外。
 */
class PptBinary private constructor(
    private val bytes: ByteArray,
    /** 顶层记录（一般是 `Document` 容器，也可能是增量存盘留下的散装记录）。 */
    val roots: List<Rec>,
    /** `Pictures` 流原始字节，没有就是 null（形状的图片靠它按 blipIndex 找）。 */
    private val picturesBytes: ByteArray?
) {

    /** 调试用：取某条记录的正文（去 8 字节头）。 */
    internal fun payloadOf(r: Rec): ByteArray = r.payload(bytes)

    /** 一条记录：[start] 含 8 字节头，[end] 是开区间（下一条的起点）。 */
    class Rec(
        val ver: Int,
        val instance: Int,
        val type: Int,
        val start: Int,
        val end: Int,
        val children: List<Rec>
    ) {
        val isContainer: Boolean get() = ver == 0xF
        val len: Int get() = end - start - 8

        /** 正文（去掉 8 字节头）。 */
        fun payload(b: ByteArray): ByteArray = b.copyOfRange(minOf(start + 8, end), end)

        /** 递归收集某种类型的子记录（含自身层级的兄弟）。 */
        fun findAll(type: Int, out: ArrayList<Rec> = ArrayList()): List<Rec> {
            if (this.type == type) out.add(this)
            for (c in children) c.findAll(type, out)
            return out
        }

        /** 只找直接子项，用于「这张片子里的」这种限定范围的取数。 */
        fun direct(type: Int): List<Rec> = children.filter { it.type == type }

        override fun toString(): String = "%04X".format(type) +
            if (isContainer) "(i=%X,%d)".format(instance, children.size) else "(%d)".format(len)
    }

    /** 整棵树里某种类型的所有记录（后序无所谓，按出现顺序给）。 */
    fun all(type: Int): List<Rec> {
        val out = ArrayList<Rec>()
        roots.forEach { it.findAll(type, out) }
        return out
    }

    /** 从某处起按 4 字节小端取整数（记录内容全靠这个读）。 */
    fun u32(at: Int): Int =
        if (at + 4 > bytes.size) 0
        else (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8) or
            ((bytes[at + 2].toInt() and 0xFF) shl 16) or ((bytes[at + 3].toInt() and 0xFF) shl 24)

    fun u16(at: Int): Int =
        if (at + 2 > bytes.size) 0 else (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)

    /** 有符号 16 位：客户端锚点的矩形就是这么存的（1/8 磅，可以为负）。 */
    fun i16(at: Int): Int {
        val v = u16(at)
        return if (v > 0x7FFF) v - 0x10000 else v
    }

    /** 记录正文里第 [pos] 个 u32（[pos] 相对正文起点）。 */
    fun field(r: Rec, pos: Int): Int = u32(r.start + 8 + pos)

    fun payloadBytes(r: Rec): ByteArray = r.payload(bytes)

    /** 缩进树，取证用。 */
    fun describe(limit: Int = 400): String {
        val sb = StringBuilder()
        var n = 0
        fun walk(r: Rec, depth: Int) {
            if (n++ > limit) return
            sb.append("  ".repeat(depth)).append(r).append(" @").append(r.start).append('\n')
            r.children.forEach { walk(it, depth + 1) }
        }
        roots.forEach { walk(it, 0) }
        return sb.toString()
    }

    companion object {
        /** 把一段 OfficeArt 记录流交给同一套 Escher 形状解析（doc/xls 的 Drawing 里也是这些记录）。 */
        fun officeArtShapes(bytes: ByteArray): List<EscherShape> {
            if (bytes.size < 8) return emptyList()
            val recs = parse(bytes)
            val box = Rec(0xF, 0, 0, 0, bytes.size, recs)
            return PptBinary(bytes, recs, null).escherShapes(box)
        }

        // [MS-PPT] RecordId（十进制取自 POI 的 RecordTypes 表，对照规范核过）
        const val DOCUMENT = 0x03E8
        const val DOCUMENT_ATOM = 0x03E9
        const val SLIDE = 0x03EE
        const val SLIDE_ATOM = 0x03EF
        const val NOTES = 0x03F0
        const val NOTES_ATOM = 0x03F1
        const val SLIDE_PERSIST_ATOM = 0x03F3
        const val MAIN_MASTER = 0x03F8
        const val EX_OBJ_LIST = 0x0409
        const val PP_DRAWING_GROUP = 0x040B
        const val PP_DRAWING = 0x040C
        const val OUTLINE_TEXT_REF_ATOM = 0x0F9E
        const val TEXT_HEADER_ATOM = 0x0F9F
        const val TEXT_CHARS_ATOM = 0x0FA0
        const val STYLE_TEXT_PROP_ATOM = 0x0FA1
        const val TEXT_BYTES_ATOM = 0x0FA8
        const val SLIDE_LIST_WITH_TEXT = 0x0FF0
        const val USER_EDIT_ATOM = 0x0FF5
        const val FONT_ENTITY_ATOM = 0x0FB7
        const val FONT_COLLECTION = 0x07D5
        const val TX_MASTER_STYLE_ATOM = 0x0FA3
        const val MASTER_TEXT_PROP_ATOM = 0x0FA2
        const val TEXT_RULER_ATOM = 0x0FA6
        const val TEXT_SPEC_INFO_ATOM = 0x0FAA
        const val C_STRING_ATOM = 0x0FBA

        /**
         * [MS-PPT] 2.9.18 TextPFException（段落）与 2.9.20 TextCFException（字符）的掩码值。
         * 键用掩码本身而不是位号：字符样式低 16 位是一整块 2 字节位域（粗体/斜体/下划线…），
         * 段落那几个 0xE0000 也占 3 位却只有一个值——按位号根本对不上号。
         */
        const val P_FLAGS = 0x0000000F
        const val P_BULLET_CHAR = 0x00000080
        const val P_BULLET_FONT = 0x00000010
        const val P_BULLET_SIZE = 0x00000040
        const val P_BULLET_COLOR = 0x00000020
        const val P_ALIGN = 0x00000800
        const val P_LINE_SPACING = 0x00001000
        const val P_SPACE_BEFORE = 0x00002000
        const val P_SPACE_AFTER = 0x00004000
        const val P_TEXT_OFFSET = 0x00000100
        const val P_BULLET_OFFSET = 0x00000400
        const val P_TAB_SIZE = 0x00008000
        const val P_TAB_STOPS = 0x00100000
        const val P_FONT_ALIGN = 0x00010000
        const val P_WRAP = 0x000E0000
        const val P_TEXT_DIR = 0x00200000
        const val P_BULLET_BLIP = 0x00800000
        const val P_BULLET_SCHEME = 0x01000000
        const val P_HAS_BULLET_SCHEME = 0x02000000

        const val C_FLAGS = 0x0000FFFF
        const val C_FONT_INDEX = 0x00010000
        const val C_FONT_SIZE = 0x00020000
        const val C_FONT_COLOR = 0x00040000
        const val C_SUPERSCRIPT = 0x00080000
        const val C_PP10_EXT = 0x00100000
        const val C_ASIAN_FONT = 0x00200000
        const val C_ANSI_FONT = 0x00400000
        const val C_SYMBOL_FONT = 0x00800000
        const val C_NEW_ASIAN_FONT = 0x01000000
        const val C_CS_FONT = 0x02000000
        const val C_PP11_EXT = 0x04000000

        /**
         * 段落属性槽的**读取顺序**（宽度单位字节，-1 = 变长先读个数，0 = 占位不占字节）。
         *
         * 顺序照 [MS-PPT] 2.9.18 的字段表，跟掩码位号顺序不一样：0x80（bullet.char）排在 0x10
         * （bullet.font）前面、0x800（对齐）排在 0x1000 前面。位号序读会在多条属性时错位。
         */
        val PARA_PROPS = arrayOf(
            P_FLAGS to 2, P_BULLET_CHAR to 2, P_BULLET_FONT to 2, P_BULLET_SIZE to 2, P_BULLET_COLOR to 4,
            P_ALIGN to 2, P_LINE_SPACING to 2, P_SPACE_BEFORE to 2, P_SPACE_AFTER to 2, P_TEXT_OFFSET to 2,
            P_BULLET_OFFSET to 2, P_TAB_SIZE to 2, P_TAB_STOPS to -1, P_FONT_ALIGN to 2, P_WRAP to 2,
            P_TEXT_DIR to 2, P_BULLET_BLIP to 0, P_BULLET_SCHEME to 0, P_HAS_BULLET_SCHEME to 0
        )

        /** 字符属性槽的读取顺序，口径同 [PARA_PROPS]（[MS-PPT] 2.9.20）。 */
        val CHAR_PROPS = arrayOf(
            C_PP10_EXT to 0, C_NEW_ASIAN_FONT to 0, C_CS_FONT to 0, C_PP11_EXT to 0,
            C_FLAGS to 2, C_FONT_INDEX to 2, C_ASIAN_FONT to 2, C_ANSI_FONT to 2, C_SYMBOL_FONT to 2,
            C_FONT_SIZE to 2, C_FONT_COLOR to 4, C_SUPERSCRIPT to 2
        )
        const val COLOR_SCHEME_ATOM = 0x07F0
        const val VIEW_INFO = 0x03FC
        const val ROUND_TRIP_HF_PLACEHOLDER12 = 0x0420

        /** 持久化指针表：把 refID 映射到「流内字节偏移」，页序/容器定位全靠它。 */
        const val PERSIST_PTR_FULL = 6001
        const val PERSIST_PTR_INCREMENTAL = 6002

        /** SlideListWithText 的头 instance：0=幻灯片 1=母版 2=备注（POI 常量与 18 份真样本计数双向对上的）。 */
        const val SLWT_SLIDES = 0
        const val SLWT_MASTERS = 1
        const val SLWT_NOTES = 2

        /**
         * [MS-ODRAW] OfficeArt 记录号（对照 POI 的 EscherRecordTypes 与 18 份真样本的树形核过）：
         * `F002` 整幅图 → `F003` 形状组 → 每个形状一个 `F004`；`F00A` 给 shapeId/flags，`F00B` 是属性表
         * （条数取自记录头 instance），`F00D` 装 PPT 的文本原子，`F010` 是 PowerPoint 的形状矩形，
         * `F011` 装 PPT 自己的子记录（如 `F011`→OEPlaceholderAtom）。
         */
        const val MSO_DGG_CONTAINER = 0xF000
        const val MSO_BSTORE_CONTAINER = 0xF001
        const val MSO_DGCONTAINER = 0xF002
        const val MSO_SPGR_CONTAINER = 0xF003
        const val MSO_SP_CONTAINER = 0xF004
        const val MSO_SOLVER_CONTAINER = 0xF005
        const val MSO_DGG = 0xF006
        const val MSO_BSE = 0xF007
        const val MSO_DG = 0xF008
        const val MSO_SPGR = 0xF009
        const val MSO_SP = 0xF00A
        const val MSO_OPT = 0xF00B
        const val MSO_CLIENT_TEXTBOX = 0xF00D
        const val MSO_CHILD_ANCHOR = 0xF00F
        const val MSO_CLIENT_ANCHOR = 0xF010
        const val MSO_CLIENT_DATA = 0xF011
        const val MSO_TEXTBOX = 0xF00C
        /**
         * 本片的 8 色方案（RT_PALETTE，POI 的 `ColorSchemeAtom`，正文固定 32 字节 = 8×「红绿蓝 0」）。
         * 顺序是 背景、文字与线条、阴影、标题字、填充、协调色、超链接、访问过的超链接。
         * 实测 PowerPoint 存的 `4F 81 BD`/`C0 50 4D`/`00 00 FF` 正是 Office 主题的 accent1/accent2/链接蓝，
         * 所以字节序就是红绿蓝（不是 Windows PALETTEENTRY 的 BGR）。
         */
        const val PALETTE_ATOM = 0x07F0
        /** 最近使用色表（POI 的 `COLOR_MRU`）：形状色不会指到这里，只是别把它误当调色板。 */
        const val COLOR_MRU = 0xF11A
        const val BLIP_EMF = 0xF01A
        const val BLIP_WMF = 0xF01B
        const val BLIP_PICT = 0xF01C
        const val BLIP_JPEG = 0xF01D
        const val BLIP_PNG = 0xF01E
        const val BLIP_DIB = 0xF01F
        const val BLIP_TIFF = 0xF029

        /** OfficeArtSp 的 flags（POI 的 EscherSpRecord 常量）。 */
        const val SP_GROUP = 0x0001
        const val SP_CHILD = 0x0002
        const val SP_PATRIARCH = 0x0004
        const val SP_DELETED = 0x0008
        const val SP_OLE = 0x0010
        const val SP_HAVE_MASTER = 0x0020
        const val SP_FLIP_H = 0x0040
        const val SP_FLIP_V = 0x0080
        const val SP_CONNECTOR = 0x0100
        const val SP_HAVE_ANCHOR = 0x0200
        const val SP_BACKGROUND = 0x0400
        const val SP_HAVE_SHAPE_TYPE = 0x0800

        /** OfficeArtFOPT 属性号：位 14=复杂值，位 13=值是 blip 索引，低 14 位才是属性号。 */
        const val OPT_COMPLEX = 0x8000
        const val OPT_BLIP = 0x4000
        const val OPT_ID_MASK = 0x3FFF
        const val P_CROP_TOP = 0x0100
        const val P_CROP_BOTTOM = 0x0101
        const val P_CROP_LEFT = 0x0102
        const val P_CROP_RIGHT = 0x0103
        const val P_BLIP = 0x0104
        const val P_GEOM_LEFT = 0x0140
        const val P_GEOM_TOP = 0x0141
        const val P_GEOM_RIGHT = 0x0142
        const val P_GEOM_BOTTOM = 0x0143
        const val P_GEOM_PATH = 0x0144
        const val P_GEOM_VERTICES = 0x0145
        const val P_GEOM_SEGMENTS = 0x0146
        const val P_FILL_TYPE = 0x0180
        const val P_FILL_COLOR = 0x0181
        const val P_FILL_BACK_COLOR = 0x0183
        /** `fNoFillHitTest`：位 0x10 = 这形状要填充（LibreOffice `ApplyFillAttributes` 同判据）。 */
        const val P_FILL_HITTEST = 0x01BF
        const val P_LINE_COLOR = 0x01C0
        const val P_LINE_TYPE = 0x01C4
        const val P_LINE_WIDTH = 0x01CB
        const val P_TEXT_ID = 0x0080
        const val P_TEXT_LEFT = 0x0081
        const val P_TEXT_TOP = 0x0082
        const val P_TEXT_RIGHT = 0x0083
        const val P_TEXT_BOTTOM = 0x0084
        const val P_SHAPE_NAME = 0x0380

        /** [MS-PPT] 形状客户端数据里嵌的占位符记录。 */
        const val OE_PLACEHOLDER_ATOM = 0x0BC3
        const val EX_OBJ_REF_ATOM = 0x0BC1

        /** [MS-ODRAW] 属性号（名字与号都按 POI 的 EscherPropertyTypes 抄的，实测频次见单测注释）。 */
        const val P_TRANSFORM_ROTATION = 0x0004
        const val P_PROTECTION_LOCK = 0x007F
        const val P_TEXT_SIZE_TO_FIT = 0x00BF
        const val P_TEXT_WRAP = 0x0085
        const val P_TEXT_ANCHOR = 0x0087
        const val P_BLIP_FILENAME = 0x0105
        const val P_BLIP_TRANSPARENT = 0x0107
        const val P_GEOM_ADJUST = 0x0147
        /** 第二个调整值：标注气泡里是尖角端的 y（与 [P_GEOM_ADJUST] 同为 1/65536、相对主体中心）。 */
        const val P_GEOM_ADJUST2 = 0x0148
        const val P_GEOM_FILL_OK = 0x017F
        const val P_FILL_OPACITY = 0x0182
        const val P_FILL_PATTERN_TEXTURE = 0x0186
        const val P_FILL_PAT_TEXTURE = 0x0187
        const val P_LINE_BACK_COLOR = 0x01C2
        const val P_LINE_FILL_BLIP = 0x01C5
        const val P_LINE_DASHING = 0x01CE
        /** 箭头端按 POI `EscherPropertyTypes` 纠过号：0x01D0=起点箭头、0x01D1=终点箭头（0x01D4 是箭头宽度，别当箭头类型用）。 */
        const val P_LINE_START_ARROW = 0x01D0
        const val P_LINE_END_ARROW = 0x01D1
        const val P_LINE_JOIN = 0x01D6
        /** 有这条就是连接线（实测 customGeo p17 三条 Straight Arrow Connector 都带 0303，且整份文件没有 CnxAtom/flip 记录）。 */
        const val P_CONNECTOR_STYLE = 0x0303

        /** 属性值是 17 位角度（1/65536 度）的只有旋转。 */

        /** 存储表里空槽的 uid（实测 37625.ppt 第 19/20/22~25 项全零，指向的图没存进来）。 */
        const val ZERO_UID = "00000000000000000000000000000000"

        /** 复杂属性里「数组型」的那几个：前 6 字节是 `元素数(2) | 保留(2) | 元素长(2)`，元素长可能是负数。 */
        val ARRAY_PROPS = setOf(0x0145, 0x0146, 0x01CF, 0x0383, 0x039F, 0x03A0, 0x0151)

        /**
         * `1/8 磅` → EMU 的分子（1 磅 = 12700 EMU，1/8 磅 = 1587.5，所以乘 3175 除 2）。
         * PPT 的锚点、组矩形、几何属性全用 1/8 磅；pptx/EMU 是 #97 合成时要的单位。
         */
        const val EMU_NUM = 3175

        fun toEmu(unitsOfEighthPoint: Int): Int =
            if (unitsOfEighthPoint < 0) 0 else ((unitsOfEighthPoint.toLong() * EMU_NUM) / 2).toInt()

        /** 1/8 磅 → 磅。 */
        fun toPoints(unitsOfEighthPoint: Int): Double = unitsOfEighthPoint / 8.0

        /** 1 磅 = 12700 EMU。实测形状属性里的文本内缩进、线宽都用 EMU（不是几何用的 1/8 磅）。 */
        const val EMU_PER_PT = 12700
        fun emuToPoints(v: Int): Double = v / EMU_PER_PT.toDouble()

        /**
         * 线性展开一条字节流里的记录。[from] 到 [until] 之间可能夹着「已释放」的填充（Word/PPT 增量存盘会把
         * 旧内容留在原地），所以解析失败不抛，只在那一条处停下并把剩下的当垃圾跳过——上层拿到的树可能偏少，
         * 但绝不会读到流外或崩掉。
         */
        fun parse(bytes: ByteArray, from: Int = 0, until: Int = bytes.size, depth: Int = 0): List<Rec> {
            val out = ArrayList<Rec>()
            if (depth > 64) return out
            var pos = from
            while (pos + 8 <= until) {
                val head = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[pos + 2].toInt() and 0xFF) shl 16) or ((bytes[pos + 3].toInt() and 0xFF) shl 24)
                val ver = head and 0xF
                val instance = (head ushr 4) and 0xFFF
                val type = (head ushr 16) and 0xFFFF
                val len = (bytes[pos + 4].toInt() and 0xFF) or ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
                    ((bytes[pos + 6].toInt() and 0xFF) shl 16) or ((bytes[pos + 7].toInt() and 0xFF) shl 24)
                if (len < 0 || pos + 8 + len > until) break
                val end = pos + 8 + len
                val kids = if (ver == 0xF) parse(bytes, pos + 8, end, depth + 1) else emptyList()
                // 容器子项解析不满长度时（子记录头不合法）把差额的字节当作填充，不报错。
                out.add(Rec(ver, instance, type, pos, end, kids))
                pos = end
            }
            return out
        }

        /** 从复合文档里取 `PowerPoint Document`（外加 `Pictures` 流）并解析；不是 .ppt 就返回 null。 */
        fun open(cf: CompoundFile): PptBinary? {
            val doc = cf.read("PowerPoint Document") ?: return null
            if (doc.size < 16) return null
            return PptBinary(doc, parse(doc), cf.read("Pictures")?.takeIf { it.size > 16 })
        }

        /** 从复合文档整份读取：容器 → PowerPoint Document → 代码页 → 逐页文字。 */
        fun deck(cf: CompoundFile): Deck? {
            val ppt = open(cf) ?: return null
            return Deck(ppt.slides(codepageOf(cf)), codepageOf(cf), PropSet.read(cf, summaryName()))
        }

        /** `SummaryInformation` 流名首字符是 0x05，写成字面转义容易在工具链里出问题，这里用表达式拼。 */
        fun summaryName(): String = "${5.toChar()}SummaryInformation"

        /** 文档代码页：取不到就按 936（中文版 PowerPoint 的默认），不能让正文字符乱掉。 */
        fun codepageOf(cf: CompoundFile): Int =
            runCatching { PropSet.read(cf, summaryName())?.codepage?.takeIf { it > 0 } }.getOrNull() ?: 936

        /** TextHeaderAtom 的 textType（[MS-PPT] 2.6.5）翻成人话，标题/正文/备注要分开处理。 */
        fun textRole(v: Int): String = when (v) {
            0 -> "居中标题"; 1 -> "标题"; 2 -> "正文"; 3 -> "备注"; 4 -> "其他"
            5 -> "居中标题按正文"; 6 -> "标题按正文"; 7 -> "讲义"; 0xFFFF -> "未定"; else -> "类型$v"
        }
    }

    /** 一张片子：标题、正文（各段按出现顺序拼接）、备注。 */
    data class SlideText(val no: Int, val slideId: Int, val title: String, val body: String, val notes: String) {
        /** 给模型看的形态：标题一行、正文逐段、备注单列。 */
        fun asText(): String = buildString {
            if (title.isNotBlank()) append(title.trim()).append('\n')
            if (body.isNotBlank()) append(body.trim()).append('\n')
            if (notes.isNotBlank()) append("（备注）").append(notes.trim()).append('\n')
        }.trim()
    }

    /**
     * 取出 [r] 这条文本原子的字符串。TextCharsAtom 是 UTF-16LE；TextBytesAtom 是 8 位 ANSI，
     * 得按文档代码页解（中文演示文稿一般是 936=GBK），拿不到代码页就退回 windows-1252，
     * 保证「至少能看见字」而不是整段丢掉。
     */
    fun textOf(r: Rec, codepage: Int): String = cleanText(
        when (r.type) {
            TEXT_CHARS_ATOM -> String(payloadBytes(r), Charsets.UTF_16LE)
            TEXT_BYTES_ATOM -> String(payloadBytes(r), PropSet.charsetFor(codepage))
            else -> ""
        }
    )

    /** 原样解一条正文原子（不翻控制符），样式按字符对齐时要用它。 */
    fun rawTextOf(r: Rec, codepage: Int): String = when (r.type) {
        TEXT_CHARS_ATOM -> String(payloadBytes(r), Charsets.UTF_16LE)
        TEXT_BYTES_ATOM -> String(payloadBytes(r), PropSet.charsetFor(codepage))
        else -> ""
    }

    /**
     * PPT 把排版信息塞在文本字符里：0x0D 是段落分隔、0x0C 是新页、0x0B 是段内软换行、
     * 0x01/0x02 是嵌入对象与媒体的占位符、0x05 是「引用标题/日期」的字段号。
     * 原样交出去就是一堆看不见的方块，所以统一翻成换行或写明「[对象]」。
     */
    private fun cleanText(s: String): String {
        if (s.isEmpty()) return s
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                '\u000D', '\u000C', '\u000B' -> sb.append('\n')
                '\u0001', '\u0002' -> sb.append("[对象]")
                '\t' -> sb.append(' ')
                else -> if (ch.code >= 0x20 || ch == '\n') sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    /** 比对用的归一化：抹掉空白，只留看得见的字，用来判断某段是不是已经在形状里给过了。 */
    private fun flow(s: String): String = s.replace(Regex("\\s+"), "")

    /** refID → `PowerPoint Document` 流内字节偏移。后写的 PersistPtr 覆盖先写的（增量存盘会追加新表）。 */
    fun persistPtrs(): Map<Int, Int> {
        val out = LinkedHashMap<Int, Int>()
        for (p in all(PERSIST_PTR_FULL) + all(PERSIST_PTR_INCREMENTAL)) {
            val b = payloadBytes(p)
            var pos = 0
            while (pos + 4 <= b.size) {
                val info = le32(b, pos)
                pos += 4
                val base = info and 0xFFFFF
                val cnt = (info ushr 20) and 0xFFF
                if (cnt > (b.size - pos) / 4) break
                for (i in 0 until cnt) out[base + i] = le32(b, pos + i * 4)
                pos += cnt * 4
            }
        }
        return out
    }

    private fun le32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    /**
     * 逐页取词。
     *
     * 每页「现在」的正文其实存在 `Slide` 容器自己肚子里：`PPDrawing → F002(形状) → F00D(客户端数据)`
     * 下面嵌着 `TextHeaderAtom + TextChars/BytesAtom`，一个形状一段。`SlideListWithText` 只是历史表：
     * 增量存盘会整段重写，旧段留在流里，光按「最后一段」读会把删掉的页当成有字、把没改动的页读成空
     * （41071.ppt 实测：最后一段没有文本原子，容器里那句 «Fundera, planera och involvera.» 才是正文）。
     *
     * 所以分工是——页序与 refID 取幻灯片文本表（头 instance 0 的段序，POI 同法；1=母版 2=备注，
     * 段数/容器数在 18 份真样本上双向对上）；容器靠 PersistPtr 把 refID 翻成流内偏移找回，
     * 实测 485/485 段都落到 `Slide` 容器；文字优先读容器内嵌，读不到才退回文本表；
     * 备注走 `Notes` 容器（`NotesAtom` 正文偏移 0 就是所属页的 slideId）。
     */
    fun pages(codepage: Int): List<PageInfo> {
        val ptr = persistPtrs()
        val live = HashSet<Int>()
        for (v in ptr.values) live.add(v)
        val byStart = HashMap<Int, Rec>()
        for (r in all(SLIDE)) if (live.isEmpty() || r.start in live) byStart[r.start] = r
        val notesBySlide = HashMap<Int, Rec>()
        for (r in all(NOTES)) {
            if (live.isNotEmpty() && r.start !in live) continue
            val na = r.children.firstOrNull { it.type == NOTES_ATOM } ?: continue
            val sid = field(na, 0)
            if (sid > 0) notesBySlide[sid] = r
        }

        val titles = HashMap<Int, StringBuilder>()
        val bodies = HashMap<Int, StringBuilder>()
        val notes = HashMap<Int, StringBuilder>()
        val refs = HashMap<Int, Int>()
        val slwt = HashMap<Int, ArrayList<SlwtBlock>>()
        val seen = ArrayList<ArrayList<Int>>()  // 各次存盘出现的页序，最后一份说了算
        val allIds = ArrayList<Int>()

        for (list in all(SLIDE_LIST_WITH_TEXT)) {
            val episode = ArrayList<Int>()
            var cur = -1
            var role = -1
            for ((i, c) in list.children.withIndex()) {
                when (c.type) {
                    SLIDE_PERSIST_ATOM -> {
                        val sid = field(c, 12)
                        cur = -1
                        when (list.instance) {
                            SLWT_SLIDES -> {
                                titles.getOrPut(sid) { StringBuilder() }.setLength(0)
                                bodies.getOrPut(sid) { StringBuilder() }.setLength(0)
                                refs[sid] = field(c, 0)
                                if (sid !in allIds) allIds.add(sid)
                                slwt[sid] = ArrayList()
                                cur = sid
                                if (sid !in episode) episode.add(sid)
                            }
                            SLWT_NOTES -> {
                                notes.getOrPut(sid) { StringBuilder() }.setLength(0)
                                cur = sid
                            }
                            else -> Unit          // 母版文字每张片子都重复一遍，不算内容
                        }
                    }
                    TEXT_HEADER_ATOM -> role = field(c, 0)
                    TEXT_CHARS_ATOM, TEXT_BYTES_ATOM -> {
                        if (cur < 0) continue
                        val t = textOf(c, codepage)
                        if (t.isBlank()) continue
                        if (list.instance == SLWT_SLIDES) {
                            val next = list.children.getOrNull(i + 1)
                            slwt.getOrPut(cur) { ArrayList() }.add(
                                SlwtBlock(role, c, next?.takeIf { it.type == STYLE_TEXT_PROP_ATOM }))
                        }
                        val sink = when {
                            list.instance == SLWT_NOTES -> notes[cur]
                            // 0=居中标题 1=标题 进标题；2=正文 4=其他 5/6=标题按正文 7=讲义 都进正文，不丢字
                            role == 0 || role == 1 -> titles[cur]
                            else -> bodies[cur]
                        }
                        sink?.append(t)?.append('\n')
                    }
                }
            }
            if (list.instance == SLWT_SLIDES && episode.isNotEmpty()) seen.add(episode)
        }

        val order = ArrayList<Int>()
        for (ep in seen) {
            for (sid in ep) order.remove(sid)
            order.addAll(ep)
        }
        for (sid in allIds) if (sid !in order) order.add(sid)
        // 文本表整张缺失的坏文件：退化成按 PersistPtr 里活着的 Slide 容器顺序出页，至少不空手。
        if (order.isEmpty()) {
            for (r in all(SLIDE)) if (r.start in live) { order.add(-1); refs[-1] = r.start }
        }

        val out = ArrayList<PageInfo>()
        for (sid in order) {
            val refId = refs[sid] ?: -1
            val box = if (sid == -1) byStart[refId] else byStart[ptr[refId]]
            val shapes = shapeTexts(box, codepage)
            var title = shapes.filter { it.role == 0 || it.role == 1 }.joinToString("\n") { it.text }
            var body = shapes.filter { it.role != 0 && it.role != 1 }.joinToString("\n") { it.text }
            if (title.isEmpty() && body.isEmpty()) {
                title = titles[sid]?.toString()?.trim() ?: ""
                body = bodies[sid]?.toString()?.trim() ?: ""
            }
            // 形状和文本表谁都不全（实测 render-sample 29 页里 9 页、共 135 段只在文本表里，页 13
            // 只剩 16 个字；反过来形状带新版、文本表留着旧版的页也有）。逐段比对，没给过的一律补，
            // 一段都不许静默少给模型；同一版重复出现的（增量存盘会整张重写）只补一次。
            val flat = StringBuilder(flow(title)).append(flow(body))
            val moreT = ArrayList<String>()
            val moreB = ArrayList<String>()
            for (b in slwt[sid] ?: emptyList()) {
                val t = textOf(b.text, codepage).trim()
                val k = flow(t)
                if (k.isEmpty() || flat.contains(k)) continue
                flat.append(k)
                if (b.role == 0 || b.role == 1) moreT.add(t) else moreB.add(t)
            }
            // 再从形状兜一遍：文本表整张缺失的坏文件，字只在容器里。
            for (s in shapes) {
                val k = flow(s.text)
                if (k.isEmpty() || flat.contains(k)) continue
                flat.append(k)
                if (s.role == 0 || s.role == 1) moreT.add(s.text) else moreB.add(s.text)
            }
            if (moreT.isNotEmpty()) title = (listOf(title) + moreT).filter { it.isNotBlank() }.joinToString("\n")
            if (moreB.isNotEmpty()) body = (listOf(body) + moreB).filter { it.isNotBlank() }.joinToString("\n")
            // 图表/公式的正文**只存在图元里**（实测 37625.ppt 一个图表 226 条 EMR_EXTTEXTOUTW），
            // 幻灯片正文一个字都没有；不抠出来模型就看不到这份内容。
            val meta = metaTextFor(box)
            if (meta.isNotEmpty()) body = (body + "\n" + meta).trim()
            var note = ""
            val nbox = notesBySlide[sid]
            if (nbox != null) note = shapeTexts(nbox, codepage).joinToString("\n") { s -> s.text }
            if (note.isEmpty()) {
                val nid = box?.direct(SLIDE_ATOM)?.firstOrNull()?.let { field(it, 16) } ?: 0
                if (nid > 0) note = notes[nid]?.toString()?.trim() ?: ""
            }
            out.add(PageInfo(out.size + 1, sid, refId, box, nbox, shapes,
                slwt[sid] ?: emptyList(), title.trim(), body.trim(), note.trim()))
        }
        return out
    }

    /** 一个形状的正文：占位符类型（`TextHeaderAtom.textType`）、文字、所在形状容器。 */
    class ShapeText(val role: Int, val text: String, val shape: Rec?)

    /**
     * 文本表（`SlideListWithText`）里的一段正文 + 紧随其后的样式原子。
     * 占位符形状常常只留一个 `OutlineTextRefAtom`，真正的字在文本表这条流里，按角色对回去才有位置。
     */
    class SlwtBlock(val role: Int, val text: Rec, val style: Rec?)

    /**
     * 抠出一个容器（`Slide`/`Notes`/`MainMaster`）里所有形状的内嵌正文。
     *
     * [MS-ODRAW] 的 `F002` 是形状容器、`F00D` 是它的客户端数据，PPT 把 `TextHeaderAtom` 起头的那段
     * 文字塞在 `F00D` 下面；`F011` 是组合形状，里面的 `F002` 递归进去。一个 `F00D` 里可能出现
     * 多段（表格单元格就是这么排的），每遇到一个 `TextHeaderAtom` 就切一段。
     */
    fun shapeTexts(box: Rec?, codepage: Int): List<ShapeText> {
        val out = ArrayList<ShapeText>()
        if (box == null) return out
        fun flush(role: Int, sb: StringBuilder, sp: Rec?) {
            val t = sb.toString().trim()
            if (t.isNotEmpty()) out.add(ShapeText(role, t, sp))
        }
        fun walk(r: Rec, sp: Rec?) {
            val cur = if (r.type == MSO_SP_CONTAINER) r else sp
            if (r.type == MSO_CLIENT_TEXTBOX) {
                var role = -1
                val sb = StringBuilder()
                for (c in r.children) when (c.type) {
                    TEXT_HEADER_ATOM -> { flush(role, sb, cur); sb.setLength(0); role = field(c, 0) }
                    TEXT_CHARS_ATOM, TEXT_BYTES_ATOM -> sb.append(textOf(c, codepage)).append('\n')
                    else -> Unit
                }
                flush(role, sb, cur)
                return
            }
            r.children.forEach { walk(it, cur) }
        }
        box.children.forEach { walk(it, null) }
        return out
    }

    /**
     * [MS-ODRAW] 的一个颜色值。32 位属性值里第 24–31 位是标志：
     * 实测这批样本只出现 0x00（低 24 位就是 RGB）、0x08（调色板索引）、0x10（配色方案索引）三种，
     * 后两者的低 16 位是序号，要落到具体 RGB 得再查 `ColorMap` 流或配色表——那是 #97 合成时的事。
     */
    class ColorRef(val flag: Int, val index: Int, val rgb: Int) {
        /** 0x00 时低 24 位就是颜色；0x08/0x10 时低 16 位是序号，得再查 `ColorMap` 流或配色表。 */
        val indexed: Boolean get() = flag != 0

        /**
         * 常规 0x00RRGGBB。[MS-ODRAW] 的颜色属性按「红、绿、蓝、标志」四字节排
         * （POI `EscherColorRef` 取红用的是 `0x000000FF`），所以低 24 位要红蓝对调；
         * 不对调的话所有彩色都会变成左右镜像的颜色。
         */
        val ordered: Int get() = ((rgb and 0xFF) shl 16) or (rgb and 0xFF00) or ((rgb shr 16) and 0xFF)

        override fun toString(): String = if (indexed) "flag%02X#$index".format(flag, index) else "#%06X".format(ordered)
    }

    /**
     * 一个 Escher 形状。坐标统一是 **1/8 磅**（PPT 锚点的原生单位，整页 = [pageSize]），
     * 组内子形状已按「组源矩形 → 组落点」折算过，同一个列表里的形状可以直接比大小、比先后。
     */
    class EscherShape(
        val rec: Rec,
        val id: Int,
        val flags: Int,
        val left: Int, val top: Int, val right: Int, val bottom: Int,
        val hasRect: Boolean,
        val props: Map<Int, Int>,
        val blips: Map<Int, Int>,
        val complex: Map<Int, ByteArray>,
        val phType: Int,
        val phIdx: Int,
        val exObjRef: Int,
        /** 所属组的形状 id；顶层形状是 -1。组和成员在 [MS-ODRAW] 里是兄弟记录，只能靠走树记下这层关系。 */
        val groupId: Int = -1
    ) {
        val isGroup: Boolean get() = flags and SP_GROUP != 0
        val isDeleted: Boolean get() = flags and SP_DELETED != 0
        val isChild: Boolean get() = flags and SP_CHILD != 0
        val widthUnits: Int get() = right - left
        val heightUnits: Int get() = bottom - top
        val blipIndex: Int get() = blips[P_BLIP] ?: 0

        /**
         * 这张形状「本身是张图片」时的候选序号，按优先级排好。
         *
         * 只认 `0x0104` 会把整页照片丢光：实测 37625.ppt 的街景照挂在**背景形状**
         * （flags=c00、没锚点）的图案填充纹理 `0x0186`/`0x0187` 上（`0x0180=3` + `0x0186=18`
         * → 存储表第 18 项 = 那张 287KB 的 jpg），`0x0104` 一个都没写。
         * 线的纹理 `0x01C5`（母版 545 条网格线都指同一项）、阴影用的 `0x0145`/`0x0151`
         * 本机不画阴影，都不算「这形状是张图」。
         */
        fun fillBlipIndexes(): List<Int> {
            val out = ArrayList<Int>(3)
            blips[P_BLIP]?.let { if (it > 0) out.add(it) }
            // 填充类型没写、或写着实心时，0x0186/0x0187 存的是图案序号而不是图，不能当照片画。
            val type = props[P_FILL_TYPE] ?: -1
            if (type == 2 || type == 3) {
                for (id in intArrayOf(P_FILL_PAT_TEXTURE, P_FILL_PATTERN_TEXTURE)) {
                    val v = blips[id] ?: continue
                    if (v > 0 && v !in out) out.add(v)
                }
            }
            return out
        }

        /** 锚点可以反着写（实测 AOO 存的 119877 有两个形状 `F010=0,4043,5760,862`），反着就是镜像。 */
        val isFlipped: Boolean get() = right < left || bottom < top

        /** 摆位置用的矩形：把反写的锚点归正好，`(左, 上, 右, 下)`。 */
        fun boundsUnits(): IntArray =
            intArrayOf(minOf(left, right), minOf(top, bottom), maxOf(left, right), maxOf(top, bottom))

        /** 属性没写返回 null（写了 0 也算写了，要区分就问 [hasProp]）。 */
        fun prop(id: Int): Int? = props[id]
        fun hasProp(id: Int): Boolean = props.containsKey(id)

        /** 颜色属性：第 24–31 位是标志，0x00 时低 24 位是 RGB，0x08/0x10 时低 16 位是索引。 */
        fun colorOf(id: Int): ColorRef? {
            val v = props[id] ?: return null
            return ColorRef((v ushr 24) and 0xFF, v and 0xFFFF, v and 0xFFFFFF)
        }

        /** 旋转角（度）：属性值是 1/65536 度、占 17 位。 */
        val rotationDeg: Double get() = ((props[P_TRANSFORM_ROTATION] ?: 0) and 0x1FFFF) / 65536.0

        fun emuRect(): IntArray = intArrayOf(toEmu(left), toEmu(top), toEmu(right), toEmu(bottom))
        fun name(): String = String(complex[P_SHAPE_NAME] ?: ByteArray(0), Charsets.UTF_16LE).trim()
    }

    /**
     * 组变换：把「组源矩形」里的点按两个轴各自线性映射到「组落点」，负向缩放（反写锚点）也照算。
     * [up] 是外层组的变换——嵌套组的落点写在外层组的源坐标系里，所以成员要一层层往上折算。
     */
    private class XF(
        val sl: Int, val st: Int, val sr: Int, val sb: Int,
        val dl: Int, val dt: Int, val dr: Int, val db: Int,
        val up: XF? = null
    ) {
        private fun mx(v: Int): Int {
            val x = if (sr == sl) dl + v - sl
            else dl + ((v - sl).toLong() * (dr - dl) / (sr - sl)).toInt()
            return up?.mx(x) ?: x
        }

        private fun my(v: Int): Int {
            val y = if (sb == st) dt + v - st
            else dt + ((v - st).toLong() * (db - dt) / (sb - st)).toInt()
            return up?.my(y) ?: y
        }

        fun of(l: Int, t: Int, r: Int, b: Int): IntArray = intArrayOf(mx(l), my(t), mx(r), my(b))
    }

    /**
     * 解 [MS-ODRAW] 属性表（F00B）。返回「简单值」「图片索引」「复杂数据」三份。
     *
     * 条数写在记录头的 instance 里（正文没有计数），每条 6 字节 `opid(2) | value(4)`；
     * opid 的 0x8000=复杂值（真数据跟在表后面，长度取 value 低 16 位）、0x4000=值是图片索引、
     * 低 14 位才是属性号——`bliptodisplay` 实测 opid=0x4104，只带索引、图片在 Pictures 流。
     * 数组型属性自带 `元素数(2)|保留(2)|元素长(2)` 头，元素长是**有符号**的：负数按 POI 口径折 1/4。
     * 3115 个 F00B 实测有 150 个长度算不拢（作者把最后一项的 cb 写小了），所以最后一项直接吞剩余字节，
     * 宁可这一项不准也不把后面的形状带歪。
     */
    fun foptOf(r: Rec): Triple<Map<Int, Int>, Map<Int, Int>, Map<Int, ByteArray>> {
        val base = r.start + 8
        val n = minOf(r.instance, (r.end - base) / 6)
        val simple = LinkedHashMap<Int, Int>()
        val blips = LinkedHashMap<Int, Int>()
        val cpx = ArrayList<IntArray>()
        for (i in 0 until n) {
            val raw = u16(base + i * 6)
            val v = u32(base + i * 6 + 2)
            val id = raw and OPT_ID_MASK
            if (raw and OPT_BLIP != 0) blips[id] = v and 0xFFFF else simple[id] = v
            if (raw and OPT_COMPLEX != 0) cpx.add(intArrayOf(id, v and 0xFFFF))
        }
        val complex = LinkedHashMap<Int, ByteArray>()
        var pos = base + n * 6
        for (k in cpx.indices) {
            val id = cpx[k][0]
            var size = cpx[k][1]
            if (id in ARRAY_PROPS) {
                val cnt = u16(pos)
                val esz = i16(pos + 4)
                size = 6 + cnt * (if (esz < 0) (-esz) shr 2 else esz)
            }
            if (k == cpx.lastIndex) size = maxOf(size, r.end - pos)
            val take = minOf(size, r.end - pos)
            if (take > 0) {
                complex[id] = bytes.copyOfRange(pos, pos + take)
                pos += take
            }
            if (pos >= r.end) break
        }
        return Triple(simple, blips, complex)
    }

    /**
     * 展开一个容器（`Slide`/`Notes`/`MainMaster`/`PPDrawing`）里的 Escher 形状。
     *
     * 树形是 [MS-ODRAW]：`F002 图 → F003 形状组 → F004 形状`；形状自己的信息分四块——`F00A` 给 id/标志、
     * `F00B` 给属性、`F010`（顶层）或 `F00F`（组内子形状）给矩形、`F011` 里嵌 PPT 自己的记录（占位符号就在那）。
     * 矩形口径由 10 份真样本实测定下：`F010` = 4× int16，`F00F`/`F009` = 4× int32，单位都是 1/8 磅
     * （119877 那份 720×540 的片子实测 7680=13.33 英寸）。
     * 组有两份矩形——`F009` 是「组内子形状所在的源坐标」，`F010` 是「组在页面上的落点」，
     * 子形状只有源坐标（实测组 `F009=2928,1039,5471,3858` 落点 `1039,2928,5472,3859`，
     * 三个子形状 `F00F` 按 y 1039→1958→2909→3859 平铺），所以进组要先建映射。
     */
    fun escherShapes(box: Rec?): List<EscherShape> {
        val out = ArrayList<EscherShape>()
        if (box == null) return out

        /**
         * 锚点取数口径（照搬 LibreOffice `SvxMSDffManager::GetGlobalChildAnchor`，
         * 源码注释原话 "the order of coordinates is a bit strange..."）：
         * **PowerPoint 的 8 字节 `F010` 存的是 `top, left, right, bottom`**，头两个数要换过来；
         * 写成 16 字节时才按 `left, top, right, bottom` 读。`F00F`/`F009` 是 4× int32，正常顺序。
         * 之前按 (left,top,right,bottom) 读那份 8 字节的，页 5 的表格单元格被读成「底边比顶边还高」，
         * 整页形状错位还甩出页外（859pt > 页宽 720）——黑阶梯、大色块、表格聚不出行列都源于这一个字段序。
         */
        fun rectOf(c: Rec?): IntArray? {
            if (c == null) return null
            val b = c.start + 8
            return when (c.type) {
                MSO_CLIENT_ANCHOR -> if (c.len == 16) IntArray(4) { i -> u32(b + i * 4) }
                    else intArrayOf(i16(b + 2), i16(b), i16(b + 4), i16(b + 6))
                MSO_CHILD_ANCHOR, MSO_SPGR -> IntArray(4) { i -> u32(b + i * 4).toInt() }
                else -> null
            }
        }

        /**
         * 组的坐标换算：子形状的 `F00F` 活在组的源坐标系里，要按「组源矩形 `F009` → 组落点 `F010`」
         * 逐轴线性映射到页面（源矩形退化成一条线时只做平移，见 [XF]）。
         * 母版里的占位组写的是哨兵值（实测 2cade 母版 `F009=0,0,-2147418111,-2147418111`），
         * 那种不建映射——否则整页形状会被换算飞到天上去。
         */
        fun xfOf(src: IntArray?, dst: IntArray?, up: XF?): XF? {
            if (src == null || dst == null) return null
            val limit = 1L shl 29
            if (src.any { it.toLong() > limit || it.toLong() < -limit }) return null
            if (dst.any { it.toLong() > limit || it.toLong() < -limit }) return null
            return XF(src[0], src[1], src[2], src[3], dst[0], dst[1], dst[2], dst[3], up)
        }

        fun isGroup(sp: Rec): Boolean =
            sp.children.any { it.type == MSO_SP && u32(it.start + 12) and SP_GROUP != 0 }

        fun sid(sp: Rec): Int =
            sp.children.firstOrNull { it.type == MSO_SP }?.let { u32(it.start + 8) } ?: -1

        /**
         * 组的落点：顶层组写 `F010`，本身是别人的子形状时改写 `F00F`（实测 23884 的组 221425 只有
         * `F009=4634,1308,5094,1475` + `F00F=4634,3180,5094,3347`，缺了就取不到落点、整组成员全跑偏）。
         */
        fun groupXf(sp: Rec, outer: XF?): XF? =
            xfOf(rectOf(sp.children.firstOrNull { it.type == MSO_SPGR }),
                rectOf(sp.children.firstOrNull { it.type == MSO_CLIENT_ANCHOR })
                    ?: rectOf(sp.children.firstOrNull { it.type == MSO_CHILD_ANCHOR }), outer) ?: outer

        fun build(sp: Rec, xf: XF?, gid: Int): EscherShape? {
            val hdr = sp.children.firstOrNull { it.type == MSO_SP } ?: return null
            val flags = u32(hdr.start + 12)
            if (flags and SP_DELETED != 0) return null
            var phType = -1
            var phIdx = 0
            var exObjRef = 0
            fun inner(r: Rec) {
                when (r.type) {
                    OE_PLACEHOLDER_ATOM -> { phType = u16(r.start + 8); phIdx = u16(r.start + 10) }
                    EX_OBJ_REF_ATOM -> exObjRef = u32(r.start + 8)
                    else -> Unit
                }
                r.children.forEach { inner(it) }
            }
            sp.children.firstOrNull { it.type == MSO_CLIENT_DATA }?.children?.forEach { inner(it) }
            val anchor = if (xf == null) null else rectOf(sp.children.firstOrNull { it.type == MSO_CHILD_ANCHOR })
            val rect = anchor?.let { xf?.of(it[0], it[1], it[2], it[3]) }
                ?: rectOf(sp.children.firstOrNull { it.type == MSO_CLIENT_ANCHOR })
            val p = HashMap<Int, Int>()
            val b = HashMap<Int, Int>()
            val x = HashMap<Int, ByteArray>()
            for (o in sp.children) if (o.type == MSO_OPT) {
                val (oi, ob, ox) = foptOf(o)
                p.putAll(oi); b.putAll(ob); x.putAll(ox)
            }
            return EscherShape(sp, u32(hdr.start + 8), flags,
                rect?.get(0) ?: 0, rect?.get(1) ?: 0, rect?.get(2) ?: 0, rect?.get(3) ?: 0,
                rect != null, p, b, x, phType, phIdx, exObjRef, gid)
        }

        var walkSpgr: (Rec, XF?, Int) -> Unit = { _, _, _ -> }

        fun walk(c: Rec, xf: XF?, gid: Int) {
            when (c.type) {
                MSO_SPGR_CONTAINER -> walkSpgr(c, xf, gid)
                MSO_SP_CONTAINER -> {
                    build(c, xf, gid)?.let { out.add(it) }
                    c.children.forEach { if (it.isContainer) walk(it, xf, gid) }
                }
                MSO_CLIENT_DATA -> Unit
                else -> if (c.isContainer) c.children.forEach { walk(it, xf, gid) }
            }
        }

        /**
         * 走一个 `F003 形状组容器`。[MS-ODRAW] 的组和成员是**兄弟**不是父子：`F003` 里第一个标了
         * `SP_GROUP` 的 `F004` 是组本身，它后面的 `F004`/`F003` 才是成员，全部套用组的换算。
         * 嵌套组写成 `F003 → F003 → F004(组)`，成员跟在里层那个组后面，所以壳要单独支一路。
         */
        walkSpgr = { c, outer, outerId ->
            var own = outer
            var ownId = outerId
            for (k in c.children) {
                val shell = if (k.type == MSO_SPGR_CONTAINER)
                    k.children.firstOrNull { it.type == MSO_SP_CONTAINER && isGroup(it) } else null
                val group = if (shell != null) shell
                else if (k.type == MSO_SP_CONTAINER && isGroup(k)) k else null
                if (group == null) walk(k, own, ownId)
                else if (group === k) {
                    build(k, own, ownId)?.let { out.add(it) }
                    own = groupXf(k, own)
                    ownId = sid(group)
                } else {
                    build(shell!!, own, ownId)?.let { out.add(it) }
                    val gxf = groupXf(shell, own)
                    val gid = sid(shell)
                    for (g in k.children) if (g !== shell) walk(g, gxf, gid)
                }
            }
        }

        fun top(c: Rec) {
            if (c.type == MSO_SP_CONTAINER || c.type == MSO_SPGR_CONTAINER) walk(c, null, -1)
            else if (c.isContainer) c.children.forEach { top(it) }
        }
        box.children.forEach { top(it) }
        return out
    }

    /** Pictures 流里的一张图：[bytes] 已经剥掉 Escher 头，是能直接喂给解码器的文件字节。 */
    class Picture(val type: Int, val uid: String, val bytes: ByteArray) {
        val ext: String get() = when (type) {
            BLIP_PNG -> "png"
            BLIP_JPEG, 0xF02A -> "jpg"
            BLIP_DIB -> "bmp"
            BLIP_TIFF -> "tiff"
            BLIP_WMF -> "wmf"
            BLIP_EMF -> "emf"
            BLIP_PICT -> "pict"
            else -> "bin"
        }
    }

    private fun uidOf(r: Rec): String {
        // OfficeArtFBSE 正文 = btSave(1) btCut(1) rgbUid(16)，uid 在第 3 字节起。
        // 从偏移 0 读会把 uid 错开两字节（实测 37625.ppt：错开后 364 项只对上 4 条）。
        val b = r.start + 8 + 2
        if (b + 16 > r.end) return ""
        val sb = StringBuilder(32)
        for (i in 0 until 16) sb.append("%02X".format(bytes[b + i]))
        return sb.toString()
    }

    /** 流开头可选的 PictureOffsetTable（rt=0x0412）：有就按表里的偏移找图。 */
    private fun potOffsets(b: ByteArray): List<Int>? {
        if (b.size < 12) return null
        val h = le32(b, 0)
        if (((h ushr 16) and 0xFFFF) != 0x0412) return null
        val len = le32(b, 4)
        val cnt = (len - 4) / 4
        if (cnt <= 0 || cnt > 1_000_000 || 8 + len > b.size) return null
        // 越界的条目**不能 filter 掉**：这张表的第几格就是形状写的图片序号，压缩一格后面全错位。
        return (0 until cnt).map { 8 + le32(b, 12 + it * 4) }
    }

    /**
     * Pictures 流 → 图片。119877/41071 那几份没有这条流，返回空表。
     *
     * 实测 6 份带图的 .ppt：流是一串 OfficeArtBlipFile，记录头 instance 就是 bt
     * （PNG=0x6E0、JPEG=0x46A、WMF=0x216、EMF=0x3D4、DIB=0x7A8，和 [MS-ODRAW] 1.4 的 bt 表逐个对上），
     * 正文第 8 字节起是 16 字节 uid、紧跟 PNG/JPEG 魔数——所以「按 uid 找图」是稳的。
     * 形状属性 `bliptodisplay`(0x4104) 存的是 **blipIndex**，得靠 `F007`（OfficeArtBStoreEntry：
     * instance=blipIndex、正文第 2 字节起是同一个 uid）翻译；实测 23884 有 111 个存储项但只有 86 张图，
     * 顺序号不能直接当位置用，只有 uid 查不到时才退回位置。
     */
    fun pictures(): List<Picture> = picCache ?: parsePictures().also { picCache = it }

    private var picCache: List<Picture>? = null
    private var picUidCache: Map<Int, String>? = null
    private var subStoreCache: List<Map<Int, String>>? = null

    /** 诊断用：文档级 uid 表 + 每个子文档的 uid 表（排查图片序号串页）。 */
    internal fun debugUidTables(): Pair<Map<Int, String>, List<Map<Int, String>>> =
        blipUids() to subStoreUids()

    /** 诊断用：所有 BLIP 存储表（按流顺序，含被当作文档级的那张）。 */
    internal fun debugAllStores(): List<Map<Int, String>> =
        all(MSO_BSTORE_CONTAINER).map { store ->
            val m = LinkedHashMap<Int, String>()
            store.findAll(MSO_BSE, ArrayList()).forEachIndexed { k, e ->
                val u = uidOf(e)
                if (u.length == 32 && u != ZERO_UID) m[k + 1] = u
            }
            m
        }

    /** 某个绘图（PPDrawing 容器）自己带的 BLIP 存储表：形状的 pib 序号应查这张。 */
    internal fun uidTableOf(box: Rec?): Map<Int, String> {
        if (box == null) return emptyMap()
        val store = box.findAll(MSO_BSTORE_CONTAINER, ArrayList()).firstOrNull() ?: return emptyMap()
        val entries = store.findAll(MSO_BSE, ArrayList())
        val m = LinkedHashMap<Int, String>()
        entries.forEachIndexed { k, e ->
            val u = uidOf(e)
            if (u.length == 32 && u != ZERO_UID) m[k + 1] = u
        }
        return m
    }

    private fun parsePictures(): List<Picture> {
        val b = this.picturesBytes ?: return emptyList()
        val table = potOffsets(b)
        val starts = table ?: run {
            val list = ArrayList<Int>()
            var pos = 0
            while (pos + 8 <= b.size) {
                val len = le32(b, pos + 4)
                if (len < 0 || pos + 8 + len > b.size) break
                val rt = (le32(b, pos) ushr 16) and 0xFFFF
                if (rt in 0xF01A..0xF02A) list.add(pos)
                pos += 8 + len
            }
            list
        }
        val out = ArrayList<Picture>()
        for (off in starts) {
            var pic: Picture? = null
            if (off in 0 until b.size - 7) {
                val h = le32(b, off)
                val rt = (h ushr 16) and 0xFFFF
                val len = le32(b, off + 4)
                if (rt in 0xF01A..0xF02A && len >= 0 && off + 8 + len <= b.size) {
                    val uid = StringBuilder(32).also { sb -> for (i in 0 until 16) sb.append("%02X".format(b[off + 8 + i])) }.toString()
                    val skip = if (rt == BLIP_EMF || rt == BLIP_WMF) 16 else 17
                    pic = Picture(rt, uid, b.copyOfRange(off + 8 + skip, off + 8 + len))
                }
            }
            /**
             * **位置必须一格不落地对齐 DGG 表**：形状写的图片索引就是这张表的第几格（1 基），
             * 以前遇到越界/非 blip 的条目就 `filter`/`continue` 压缩掉，后面全部前移——实测 37625.ppt
             * 页 15 的柱图（18 个多边形）在表里第 25 格，形状写 22 号却被领到第 22 格那张只有 1 个
             * 多边形的图上，页 16 的两张饼同理。空槽用「0 字节」占位，调用方按大小自然跳过。
             */
            out.add(pic ?: Picture(0, "", ByteArray(0)))
        }
        return out
    }

    /**
     * blipIndex → uid。序号 = **文档级存储表（`F001`）里第几项**（从 1 数），不是记录头的
     * instance（实测 37625.ppt 的 364 个 `F007` instance 只有 2/3/5 几种，是标志位）。
     * 增量存盘会追加好几份 `F001`，取项数最多的那份（表是往后追加的，最长的最完整、前缀顺序不变）。
     */
    fun blipUids(): Map<Int, String> {
        picUidCache?.let { return it }
        val out = LinkedHashMap<Int, String>()
        var best: Rec? = null
        var bestN = 0
        for (store in all(MSO_BSTORE_CONTAINER)) {
            val n = store.findAll(MSO_BSE, ArrayList()).size
            if (n > bestN) { bestN = n; best = store }
        }
        var idx = 0
        best?.findAll(MSO_BSE, ArrayList())?.forEach { e ->
            idx++
            val uid = uidOf(e)
            if (uid.length == 32 && uid != ZERO_UID) out[idx] = uid
        }
        picUidCache = out
        return out
    }

    /**
     * 除文档级那张表之外，每个 OLE 图表子文档（`PPDrawingGroup(040B) → DggContainer`）还各带一张存储表。
     * 实测 37625.ppt 有 14 张：文档那张的 19/20/22~25 格是空槽，而形状恰恰写了 22/20——
     * 子文档表的 22 号＝uid `E92E883A`＝存储 #25（18 个多边形＝页 15 官方那张柱状图）、
     * 20 号＝uid `8959AD0E`＝#24（7 个扇形＝页 16 那两张饼）。官方看到的图就是这么来的。
     */
    private fun subStoreUids(): List<Map<Int, String>> {
        subStoreCache?.let { return it }
        val stores = all(MSO_BSTORE_CONTAINER)
        val tables = ArrayList<Map<Int, String>>()
        var biggest = -1
        var biggestAt = -1
        for ((i, s) in stores.withIndex()) {
            val entries = s.findAll(MSO_BSE, ArrayList())
            val m = LinkedHashMap<Int, String>()
            entries.forEachIndexed { k, e ->
                val u = uidOf(e)
                if (u.length == 32 && u != ZERO_UID) m[k + 1] = u
            }
            if (entries.size > biggest) { biggest = entries.size; biggestAt = i }
            tables.add(m)
        }
        val out = ArrayList<Map<Int, String>>()
        for ((i, m) in tables.withIndex()) if (i != biggestAt && m.isNotEmpty()) out.add(m)
        subStoreCache = out
        return out
    }

    /** 序号在文档表里是空槽时，从子文档的表里同序号取；取到几张算几笔，供 notes 说明。 */
    var subStoreHits = 0
        private set

    /**
     * 形状的图片：序号先经文档级存储表翻成 uid，再拿 uid 到 `Pictures` 流里找。
     *
     * 表能用时就只认 uid——实测 37625.ppt 存储表第 21 项对应流里第 19 张，两边顺序并不一致，
     * 拿序号当位置会拿错图。
     *
     * **但表本身可能缺键**：实测 37625 的存储表只有 20 个键（1–18、21、26），而形状写了
     * 索引 20/22（第 15/16 页的图表），原来直接返回 null → 那一格只剩边框、连一句"画不了"都没有，
     * 就是用户报的「空框」。缺键时退回 LibreOffice 的口径（`msdffimp.cxx` 用
     * `m_aBLIPOffsets[nIdx-1]`，纯位置），实测 18 个两边都有的键两种口径完全一致，所以退回是安全的。
     */
    fun pictureOf(blipIndex: Int): Picture? {
        if (blipIndex <= 0) return null
        val list = pictures()
        if (list.isEmpty()) return null
        // 图表预览的权威映射在**图表子文档自己的表**里：实测 37625 页 21/25，文档表把 8/13 两个序号
        // 写成了对方图表（上一轮用户报的「21 和 25 图表对调」）；子文档表 8→柱图、13→面积图是对的。
        // 从后往前取第一个「键存在且 uid 能在 Pictures 里对上」的子表，再退回文档表。
        for (t in subStoreUids().asReversed()) {
            val u = t[blipIndex] ?: continue
            val p = list.firstOrNull { it.uid.equals(u, true) } ?: continue
            subStoreHits++
            return richTwin(p, list)
        }
        val table = blipUids()
        if (table.isNotEmpty() && !uidTableWorks()) return list.getOrNull(blipIndex - 1)
        val uid = table[blipIndex]
        if (uid != null) return list.firstOrNull { it.uid == uid } ?: list.getOrNull(blipIndex - 1)
        return list.getOrNull(blipIndex - 1)
    }

    /** 图元里的文字指纹（EMF 走 MetaText；WMF 走 WmfSvg 收集的文字）。按 uid 缓存。 */
    private val labelCache = HashMap<String, Set<String>>()

    internal fun labelsOf(p: Picture): Set<String> = labelCache.getOrPut(p.uid) {
        val raw = when (p.type) {
            BLIP_WMF -> runCatching { WmfSvg.svg(p.bytes)?.texts?.map { it.text } }.getOrNull()
            BLIP_EMF -> runCatching { MetaText.labels(p.bytes) }.getOrNull()
            else -> null
        } ?: emptyList()
        raw.map { it.trim() }.filter { it.length >= 2 }.toSet()
    }

    /**
     * 「同一张图的更完整版本」：子文档表指向的预览常是旧版（实测页 21 的柱图：图例少一项、
     * 文字被框线压住），而 Pictures 里同一张图还有一份渲染更好的（图例齐全、字号正常）。
     * 用**图元里的文字集合**做指纹，在全表里找 Jaccard 最高且字数更多的那份。
     */
    internal fun richTwin(id: Picture, list: List<Picture>): Picture {
        val il = labelsOf(id)
        if (il.size < 2) return id
        var best = id
        var bestJac = 1.0
        var bestSize = il.size
        for (p in list) {
            if (p.uid.equals(id.uid, true)) continue
            val pl = labelsOf(p)
            if (pl.size < 2) continue
            val inter = pl.count { it in il }
            val jac = inter.toDouble() / (pl.size + il.size - inter)
            // 同等相似时优先「字多」的那份（图例/标签更全）；相似度只做门槛。
            if (jac >= 0.6 && (pl.size > bestSize || (pl.size == bestSize && jac > bestJac))) {
                best = p; bestJac = jac; bestSize = pl.size
            }
        }
        return best
    }

    /** 存储表里的 uid 至少有一条能在 `Pictures` 流对上——对不上就是这份文件的 uid 写法不一样，别硬套。 */
    private fun uidTableWorks(): Boolean {
        uidTableOk?.let { return it }
        val uids = pictures().map { it.uid }.toHashSet()
        val ok = blipUids().values.any { it in uids }
        uidTableOk = ok
        return ok
    }

    private var uidTableOk: Boolean? = null

    /**
     * 一条样式 run：覆盖 [chars] 个字符（段落 run 一般把结尾的回车也算进去）。
     *
     * [vals] 的键是 [MS-PPT] 2.9.18/2.9.20 里那些**掩码值**（不是位号），值是该槽的原始整数；
     * 掩码里认不出槽位的位（PP10 扩展那类）留在 [extra] 里，宽度按 0 计——实测 10 份样本能全对拢。
     * [tabs] 只在段落 run 出现，每项 = (位置 1/8 磅, 类型)。
     */
    class StyleRun(val chars: Int, val indent: Int, val mask: Int,
                   val vals: Map<Int, Int>, val tabs: List<IntArray>, val extra: Int) {

        // —— 段落（掩码取自 2.9.18 TextPFException）——
        val paraFlags get() = vals[P_FLAGS] ?: 0
        /** 0x1 = 这段有项目符号（母版默认也带这一位，判有效要连着层级看）。 */
        val bulleted get() = paraFlags and 0x1 != 0
        val bulletChar get() = vals[P_BULLET_CHAR] ?: -1
        val bulletFont get() = vals[P_BULLET_FONT] ?: -1
        val bulletSize get() = vals[P_BULLET_SIZE] ?: -1
        val bulletColor: ColorRef? get() = colorOf(vals[P_BULLET_COLOR], 0)
        val align get() = vals[P_ALIGN] ?: -1
        val lineSpacing get() = vals[P_LINE_SPACING] ?: -1
        val spaceBefore get() = vals[P_SPACE_BEFORE] ?: -1
        val spaceAfter get() = vals[P_SPACE_AFTER] ?: -1
        val textOffset get() = vals[P_TEXT_OFFSET] ?: 0
        val bulletOffset get() = vals[P_BULLET_OFFSET] ?: 0
        val tabSize get() = vals[P_TAB_SIZE] ?: -1
        val wrapFlags get() = vals[P_WRAP] ?: -1
        val textDirection get() = vals[P_TEXT_DIR] ?: -1

        /** 行距：高 8 位是类型（0=固定磅、1=百分比、2=按行），低 8 位是值。 */
        val lineSpacingType get() = if (lineSpacing < 0) -1 else (lineSpacing ushr 8) and 0xFF
        val lineSpacingValue get() = if (lineSpacing < 0) -1 else lineSpacing and 0xFF

        // —— 字符（掩码取自 2.9.20 TextCFException）——
        val charFlags get() = vals[C_FLAGS] ?: 0
        val bold get() = charFlags and 0x0001 != 0
        val italic get() = charFlags and 0x0002 != 0
        val underline get() = charFlags and 0x0004 != 0
        val shadow get() = charFlags and 0x0010 != 0
        val strikethrough get() = charFlags and 0x0100 != 0
        val emboss get() = charFlags and 0x0200 != 0
        val fontIndex get() = vals[C_FONT_INDEX] ?: -1
        val fontSize get() = vals[C_FONT_SIZE] ?: -1
        /**
         * 字号（整磅）。[MS-PPT] 说 cfnt 是 1/100 磅，但 10 份真样本存的是整磅（20、24 这种），
         * 两边都收的写法只能按量级判：≥200 才可能是百分之一磅（200 磅的正文不存在）。
         */
        val fontSizePt get(): Int {
            val v = fontSize
            return if (v <= 0) 0 else if (v >= 200) v / 100 else v
        }
        val fontColor: ColorRef? get() = colorOf(vals[C_FONT_COLOR], 0)
        val superscript get() = vals[C_SUPERSCRIPT] ?: 0
        val asianFontIndex get() = vals[C_ASIAN_FONT] ?: -1
        val ansiFontIndex get() = vals[C_ANSI_FONT] ?: -1
        val symbolFontIndex get() = vals[C_SYMBOL_FONT] ?: -1

        /** 掩码里出现过某一位（含不定宽的扩展位）。 */
        fun has(maskValue: Int): Boolean = mask and maskValue != 0

        private fun colorOf(v: Int?, absent: Int): ColorRef? {
            val x = v ?: return null
            if (x == absent) return null
            return ColorRef((x ushr 24) and 0xFF, x and 0xFFFF, x and 0xFFFFFF)
        }

        override fun toString(): String = "%d字".format(chars) +
            (if (indent >= 0) " 级$indent" else "") + " %08X".format(mask) +
            vals.entries.sortedBy { it.key }.joinToString("") { " %06X=%d".format(it.key, it.value) }
    }

    /** 一条样式原子的解算结果：两组 run，外加「读完还剩几字节的对不拢尾巴」（0 = 严丝合缝）。 */
    class StyleSets(val paras: List<StyleRun>, val chars: List<StyleRun>, val leftover: Int, val coveredParas: Int, val coveredChars: Int)

    /**
     * 解一条 StyleTextPropAtom(0x0FA1)。
     *
     * [textSize] 必须是紧跟其后那条 TextCharsAtom/TextBytesAtom 的**字符数**：两组 run 的边界靠
     * 「累计字符数」判断（POI 同样口径，且允许比正文多出一个回车），只按字节走会把段落 run
     * 当成字符 run 读，错位 2 字节后面全乱。
     */
    fun styles(r: Rec, textSize: Int): StyleSets {
        val b = payloadBytes(r)
        var pos = 0
        val paras = ArrayList<StyleRun>()
        val chars = ArrayList<StyleRun>()
        var handled = 0
        var allowance = textSize
        while (pos + 10 <= b.size && handled < allowance && paras.size < 4096) {
            var len = u32(r.start + 8 + pos)
            if (len < 0 || handled + len > allowance + 1) len = (allowance + 1 - handled).coerceAtLeast(0)
            val indent = i16(r.start + 8 + pos + 4)
            val mask = u32(r.start + 8 + pos + 6)
            pos += 10
            val got = propsAt(b, pos, mask, PARA_PROPS)
            pos += got.first
            paras.add(StyleRun(len, indent, mask, got.second, got.third, got.fourth))
            handled += len
            if (pos < b.size && handled == textSize) allowance++   // 尾部多出来的一段（无正文的回车）
        }
        val coveredParas = handled
        handled = 0
        allowance = textSize
        while (pos + 8 <= b.size && handled < allowance && chars.size < 4096) {
            var len = u32(r.start + 8 + pos)
            if (len < 0 || handled + len > allowance + 1) len = (allowance + 1 - handled).coerceAtLeast(0)
            val mask = u32(r.start + 8 + pos + 4)
            pos += 8
            val got = propsAt(b, pos, mask, CHAR_PROPS)
            pos += got.first
            chars.add(StyleRun(len, -1, mask, got.second, emptyList(), got.fourth))
            handled += len
            if (pos < b.size && handled == textSize) allowance++
        }
        return StyleSets(paras, chars, b.size - pos, coveredParas, handled)
    }

    /** 解一条 TxMasterStyleAtom(0x0FA3)：母版/版式的默认样式，每个缩进层级一条。 */
    fun masterStyles(r: Rec): List<Pair<StyleRun, StyleRun>> {
        val b = payloadBytes(r)
        val out = ArrayList<Pair<StyleRun, StyleRun>>()
        var pos = 0
        // 正文型占位符（居中正文起）才带 indentLevel 字段，标题/备注那类没有——口径同 POI 的 init()。
        val hasIndent = r.instance >= 2
        val levels = u16(b, pos)
        pos += 2
        if (levels > 32 || levels * 12 > b.size) return out
        for (i in 0 until levels) {
            var indent = -1
            if (hasIndent && pos + 2 <= b.size) { indent = u16(b, pos); pos += 2 }
            if (pos + 4 > b.size) break
            val pmask = u32(b, pos)
            pos += 4
            val p = propsAt(b, pos, pmask, PARA_PROPS)
            pos += p.first
            if (pos + 4 > b.size) {
                out.add(StyleRun(0, indent, pmask, p.second, p.third, p.fourth) to StyleRun(0, -1, 0, emptyMap(), emptyList(), 0))
                break
            }
            val cmask = u32(b, pos)
            pos += 4
            val c = propsAt(b, pos, cmask, CHAR_PROPS)
            pos += c.first
            out.add(StyleRun(0, indent, pmask, p.second, p.third, p.fourth) to
                StyleRun(0, -1, cmask, c.second, emptyList(), c.fourth))
        }
        return out
    }

    /**
     * 按 [MS-PPT] 的槽序读掩码命中的属性；槽序**不等于**位号序（见 [PARA_PROPS] 注释），
     * 所以只能照表走。返回 (读掉几字节, 值表, 制表位, 认不出的位)。
     */
    private fun propsAt(b: ByteArray, at: Int, mask: Int,
                        table: Array<Pair<Int, Int>>): Pair4 {
        val vals = HashMap<Int, Int>()
        val tabs = ArrayList<IntArray>()
        var off = at
        var extra = 0
        var known = 0
        for ((slotMask, size) in table) {
            if (mask and slotMask == 0) continue
            known = known or (mask and slotMask)
            if (size < 0) {
                // 制表位：先 u16 个数，再每个 (位置 i16, 类型 u16)
                if (off + 2 > b.size) break
                var cnt = u16(b, off)
                off += 2
                if (cnt * 4 > b.size - off) cnt = (b.size - off) / 4
                for (i in 0 until cnt) {
                    if (off + 4 > b.size) break
                    tabs.add(intArrayOf(i16(b, off), u16(b, off + 2)))
                    off += 4
                }
                vals[slotMask] = cnt
                continue
            }
            if (size == 0) { extra = extra or slotMask; continue }
            if (off + size > b.size) break
            vals[slotMask] = if (size == 2) u16(b, off) else u32(b, off)
            off += size
        }
        extra = extra or (mask and known.inv())
        return Pair4(off - at, vals, tabs, extra)
    }

    private class Pair4(val first: Int, val second: Map<Int, Int>, val third: List<IntArray>, val fourth: Int)

    /** 以下三个是「在一条记录正文里按相对偏移取数」，越界一律给 0，不让坏长度把解析带崩。 */
    private fun u32(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 4 > b.size) 0 else le32(b, at)

    private fun u16(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 2 > b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun i16(b: ByteArray, at: Int): Int {
        val v = u16(b, at)
        return if (v > 0x7FFF) v - 0x10000 else v
    }

    /** 正文原子里数第 [index] 条的字符数（TextChars 按 UTF-16 折半，TextBytes 按单字节）。 */
    private fun textSizeOf(r: Rec): Int = when (r.type) {
        TEXT_CHARS_ATOM -> r.len / 2
        TEXT_BYTES_ATOM -> r.len
        else -> 0
    }

    /** 字体表：`FontCollection`(0x07D5) 里 `FontEntityAtom` 的出现顺序就是样式里 fontIndex 的编号。 */
    fun fonts(): List<String> {
        val out = ArrayList<String>()
        for (fc in all(FONT_COLLECTION)) {
            for (fe in fc.children.filter { it.type == FONT_ENTITY_ATOM }) {
                val b = payloadBytes(fe)
                var n = 0
                while (n + 1 < minOf(b.size, 64)) {
                    val c = u16(fe.start + 8 + n)
                    if (c == 0) break
                    n += 2
                }
                out.add(String(b, 0, n, Charsets.UTF_16LE))
            }
        }
        return out
    }

    /**
     * 一块文本（同一个 TextHeaderAtom 底下）切成的有序片段：文本 + 该片生效的样式。
     * [para] 是这段所属段落的属性，[ch] 是这段自己的字符属性，都还没叠母版。
     */
    class TextRun(val text: String, val para: StyleRun, val ch: StyleRun, val paraIndex: Int,
                  val level: Int) {
        val sizePt get() = ch.fontSizePt
        override fun toString(): String =
            "[$paraIndex/$level ${sizePt}pt${if (ch.bold) " B" else ""}${if (ch.italic) " I" else ""}] $text"
    }

    /**
     * 把一条文本原子连同它后面的样式原子切成有序片段。
     *
     * 段落 run 与字符 run 各自按字符数铺满同一段正文，所以先摊成「第 i 个字符落在第几段/第几个
     * 字符 run」，再把 (段, 字符 run) 都相同的连续字符合成一片——这样即使两者段数不一致也不串位。
     */
    fun textRuns(text: Rec, style: Rec?, codepage: Int): List<TextRun> {
        val raw = rawTextOf(text, codepage)
        if (raw.isEmpty()) return emptyList()
        val paras = ArrayList<StyleRun>()
        val chars = ArrayList<StyleRun>()
        if (style != null) {
            val ss = styles(style, textSizeOf(text))
            paras.addAll(ss.paras); chars.addAll(ss.chars)
        }
        if (paras.isEmpty()) paras.add(StyleRun(raw.length, 0, 0, emptyMap(), emptyList(), 0))
        if (chars.isEmpty()) chars.add(StyleRun(raw.length, -1, 0, emptyMap(), emptyList(), 0))
        val paraAt = IntArray(raw.length)
        val charAt = IntArray(raw.length)
        run {
            var i = 0
            for (k in paras.indices) {
                val take = minOf(paras[k].chars, raw.length - i)
                for (j in 0 until take) paraAt[i + j] = k
                i += maxOf(take, 0)
                if (i >= raw.length) break
            }
            while (i < raw.length) { paraAt[i] = paras.size - 1; i++ }
            i = 0
            for (k in chars.indices) {
                val take = minOf(chars[k].chars, raw.length - i)
                for (j in 0 until take) charAt[i + j] = k
                i += maxOf(take, 0)
                if (i >= raw.length) break
            }
            while (i < raw.length) { charAt[i] = chars.size - 1; i++ }
        }
        // 段落在正文里以 0x0D 结尾；母版层级靠段数数出来（[MS-PPT] 一个段落一条 TextPFException）
        val out = ArrayList<TextRun>()
        var i = 0
        var level = 0
        while (i < raw.length) {
            val p = paraAt[i]
            val c = charAt[i]
            var j = i
            var ended = false
            while (j < raw.length && paraAt[j] == p && charAt[j] == c) {
                // 回车算进本段末尾再断段，否则拼回去就少了这几个字符
                if (raw[j] == '\r') { j++; ended = true; break }
                j++
            }
            out.add(TextRun(raw.substring(i, j), paras[p], chars[c], p, if (paras[p].indent >= 0) paras[p].indent else level))
            i = j
            if (ended) level++
        }
        return out
    }

    /**
     * TextRulerAtom(0x0FA6)：母版给每层级的缩进/制表位，单位 **1/8 磅**（和形状锚点同一口径）。
     *
     * 字段顺序照 POI 的 `read()`：掩码之后先 cLevels 再 defaultTabSize（**不是**按位号序），
     * 然后才是制表位表，最后是 5 组「左边距/悬挂缩进」交替排列。每项都是 2 字节。
     */
    class Ruler(val levels: Int, val tabSize: Int, val tabs: List<IntArray>,
                val leftMarginUnits: IntArray, val hangingUnits: IntArray) {
        override fun toString(): String = "级(levels)=$levels 间距=$tabSize " +
            (0 until minOf(5, leftMarginUnits.size)).joinToString(" ") {
                "${it}:(${leftMarginUnits[it]},${hangingUnits[it]})"
            }
    }

    fun rulerOf(r: Rec): Ruler {
        val b = payloadBytes(r)
        var pos = 0
        val mask = u32(b, pos); pos += 4
        fun readIf(bit: Int): Int = if (mask and bit == 0) -1 else { val v = u16(b, pos); pos += 2; if (v > 0x7FFF) v - 0x10000 else v }
        val levels = readIf(0x0002)
        val tabSize = readIf(0x0001)
        val tabs = ArrayList<IntArray>()
        if (mask and 0x0004 != 0) {
            var cnt = u16(b, pos); pos += 2
            if (cnt * 4 > b.size - pos) cnt = (b.size - pos) / 4
            for (i in 0 until cnt) { tabs.add(intArrayOf(i16(b, pos), u16(b, pos + 2))); pos += 4 }
        }
        val left = IntArray(5)
        val hang = IntArray(5)
        for (i in 0 until 5) {
            left[i] = readIf(0x0008 shl i)
            hang[i] = readIf(0x0100 shl i)
        }
        return Ruler(maxOf(levels, 1), tabSize, tabs, left, hang)
    }

    /** 母版里按文本角色分组的默认样式；键是 TextHeaderAtom 的 textType（= TxMasterStyleAtom 的 instance）。 */
    fun masterDefaults(master: Rec?): Map<Int, List<Pair<StyleRun, StyleRun>>> {
        val out = LinkedHashMap<Int, List<Pair<StyleRun, StyleRun>>>()
        if (master == null) return out
        for (r in master.findAll(TX_MASTER_STYLE_ATOM, ArrayList()))
            if (!out.containsKey(r.instance)) out[r.instance] = masterStyles(r)
        return out
    }

    private var ptrCache: Map<Int, Int>? = null
    private var sheetOrderCache: List<Int>? = null
    private var masterByStartCache: HashMap<Int, Rec>? = null

    /** 持久目录（带缓存，母版换算每张片子都要查）。 */
    private fun ptrMap(): Map<Int, Int> = ptrCache ?: persistPtrs().also { ptrCache = it }

    /** 页号 = refId 在升序表里的下标（POI `HSLFSlideShow` 就是这么把 sheetId 还原回来的）。 */
    private fun sheetOrder(): List<Int> =
        sheetOrderCache ?: ptrMap().keys.sorted().also { sheetOrderCache = it }

    /**
     * 一页所属的母版容器。
     *
     * `SlideAtom.rhMaster`（正文第 12 字节）要么是带 0x80000000 标志的「用默认母版」（POI 的
     * `USES_MASTER_SLIDE_ID`，实测样本全是这种），要么是页号——页号 = refId 在持久目录升序表里的下标
     * （POI `HSLFSlideShow` 就是这么把 sheetId 还原回来的），换算回偏移才能找到容器。
     * 任一步接不上都退回第一份 `MainMaster`；一份都没有才给 null（这时只按本页样式出值）。
     */
    fun masterOf(page: PageInfo): Rec? {
        val sa = page.container?.direct(SLIDE_ATOM)?.firstOrNull() ?: return null
        val raw = field(sa, 12)
        if (raw < 0) return all(MAIN_MASTER).firstOrNull()   // 带 0x80000000 标志，按 Int 读就是负数
        val ids = sheetOrder()
        if (raw >= ids.size) return all(MAIN_MASTER).firstOrNull()
        val at = ptrMap()[ids[raw]] ?: return null
        val byStart = masterByStartCache ?: run {
            HashMap<Int, Rec>().also { m ->
                for (r in all(MAIN_MASTER)) m[r.start] = r
                for (r in all(SLIDE)) m.putIfAbsent(r.start, r)
            }.also { masterByStartCache = it }
        }
        return byStart[at] ?: all(MAIN_MASTER).firstOrNull()
    }

    /** 一页所有形状的最终文本样式（母版已叠完）。 */
    fun styledPage(page: PageInfo, codepage: Int, master: Rec? = masterOf(page)): List<List<StyledBlock>> =
        page.shapes.map { styledShape(it.shape, codepage, master) }

    private var paletteCache: IntArray? = null

    /**
     * 全片第一条 8 色方案（[PALETTE_ATOM]），只作兜底用——按页取色请看 [paletteFor]。
     * 10 份真样本里 4 份带这条记录，且 `ColorMap` 流**一份都没有**——所以序号色只能落到这张表上。
     */
    fun palette(): IntArray = paletteCache ?: run {
        val r = all(PALETTE_ATOM).firstOrNull { it.end - it.start - 8 >= 32 }
        paletteOf(r)
    }.also { paletteCache = it }

    private fun paletteOf(r: Rec?): IntArray {
        if (r == null) return IntArray(0)
        val r0 = r.findAll(PALETTE_ATOM).firstOrNull { it.end - it.start - 8 >= 32 } ?: return IntArray(0)
        return IntArray(8) { i ->
            val b = r0.start + 8 + i * 4
            ((bytes[b].toInt() and 0xFF) shl 16) or ((bytes[b + 1].toInt() and 0xFF) shl 8) or
                (bytes[b + 2].toInt() and 0xFF)
        }
    }

    /**
     * 本页该用的 8 色表。实测 37625.ppt：**每页自带一张**，页 2 是 `FFFFFF` 打头（白底黑字），
     * 而全片第一条是母版那张 `40458C` 打头的——按 [palette] 取就会把正文色和底色算成同一个，字直接看不见。
     * `SlideAtom.flags` 第 2 位（LibreOffice 同口径）表示本页跟随母版配色，这时先试母版那张。
     */
    fun paletteFor(page: PageInfo, master: Rec? = null): IntArray {
        val followMaster = page.container?.direct(SLIDE_ATOM)?.firstOrNull()
            ?.let { (u16(it.start + 16) and 2) != 0 } == true
        val own = paletteOf(page.container)
        val mst = paletteOf(master)
        val pri = if (followMaster) mst else own
        val sec = if (followMaster) own else mst
        return pri.takeIf { it.isNotEmpty() } ?: sec.takeIf { it.isNotEmpty() } ?: palette()
    }

    /**
     * 颜色 → 能用的 0x00RRGGBB（[palette] 那张全片首表）。
     * 需要按页配色时走 [colorOf] 的两参版——见 [paletteFor]。
     */
    fun colorOf(c: ColorRef?): Int? = colorOf(c, palette())

    /**
     * 颜色 → 0x00RRGGBB。判标志的口径照 LibreOffice `MSO_TEXT_CLR_ToColor`/`MSO_CLR_ToColor`：
     * 高 8 位命中 0xFE/0xFF 的是**正文直接色**（低 24 位就是 BGR，实测 37625.ppt 每片字都写
     * `0xFE000000` = 黑），不能当序号查表；0x08~0x0F、0x01 那类才查八色表；
     * 0x10/0x11 那类是系统色（按钮面/窗口字），本机没有对应值，返回 null 由调用方兜默认色。
     */
    fun colorOf(c: ColorRef?, pal: IntArray): Int? {
        if (c == null) return null
        if (c.flag and 0xFE == 0xFE) return c.ordered
        val scheme = (c.flag and 0x19) != 0 && ((c.flag and 0x08) != 0 || (c.flag and 0x10) == 0)
        if (scheme) return pal.getOrNull(c.index)
        if ((c.flag and 0x19) != 0) return null      // 系统色
        if ((c.flag and 0x04) != 0 && (c.rgb and 0x00FFFFF8) == 0) return pal.getOrNull(c.flag)
        return c.ordered
    }

    /** 一段话的最终排版参数：本页样式原子没给的项才回退到母版对应层级，再没有就是 -1。 */
    class EffPara(val level: Int, val align: Int, val bulleted: Boolean, val bulletChar: Int,
                  val lineSpacingType: Int, val lineSpacingValue: Int,
                  val spaceBeforeRaw: Int, val spaceAfterRaw: Int,
                  val leftUnits: Int, val hangingUnits: Int, val fromMaster: Boolean,
                  /** 本页掩码没给、从母版补上的属性条数（=0 说明这块根本没继承）。 */
                  val inherited: Int = 0,
                  /** 项目符号用的字体序号（[fonts] 的下标）：Wingdings 的 `w` 要按这张表才知道是菱形。 */
                  val bulletFont: Int = -1,
                  /** 符号相对正文字号的百分比（`P_BULLET_SIZE`），-1 = 没给。 */
                  val bulletSize: Int = -1) {
        val alignName get() = when (align) { 0 -> "左"; 1 -> "中"; 2 -> "右"; 3 -> "两端"; 4 -> "分散"; else -> "?" }
        override fun toString(): String = "级$level ${alignName}边距=$leftUnits 悬挂=$hangingUnits" +
            (if (bulleted) " 项目符号" else "") + (if (bulletChar >= 0) " #%04X".format(bulletChar) else "")
    }

    /** 一段里格式相同的一片字。字号见 [StyleRun.fontSizePt]——两种存法都归一到整磅了。 */
    class EffPiece(val text: String, val sizePt: Int, val bold: Boolean, val italic: Boolean,
                   val underline: Boolean, val strikethrough: Boolean, val shadow: Boolean,
                   val color: ColorRef?, val fontName: String?, val fontIndex: Int, val superscript: Int,
                   val inherited: Int = 0) {
        override fun toString(): String = "${sizePt}pt${if (bold) " B" else ""}${if (italic) " I" else ""}" +
            (if (underline) " U" else "") + (fontName?.let { " $it" } ?: "") + " «$text»"
    }

    /** 一段（回车结尾，[text] 已去掉回车）。 */
    class StyledPara(val para: EffPara, val pieces: List<EffPiece>) {
        val text: String get() = pieces.joinToString("") { it.text }.trimEnd('\r', '\n', '\u000B')
        override fun toString(): String = "$para ${pieces.joinToString("") { it.text }}"
    }

    /** 形状里一块同角色文本；[inherited] 表示正文是从母版继承来的（本页只有 OutlineTextRefAtom）。 */
    class StyledBlock(val role: Int, val paras: List<StyledPara>, val inherited: Boolean) {
        val text: String get() = paras.joinToString("\n") { it.text }.trim()
    }

    /**
     * 一个形状的文本 + 样式，母版默认已叠完（[master] 传该片所属的 `MainMaster`/版式容器）。
     *
     * 层级按「本段是第几个回车段」取，超过母版层级数就沿用最后一档——这是 PowerPoint 自己的行为，
     * [MS-PPT] 没写死。空占位符（只有 OutlineTextRefAtom）按角色回捞母版正文，标题/正文常见。
     */
    fun styledShape(sp: Rec?, codepage: Int, master: Rec?, fonts: List<String> = fonts()): List<StyledBlock> {
        if (sp == null) return emptyList()
        val box = sp.children.firstOrNull { it.type == MSO_CLIENT_TEXTBOX }
            ?: sp.children.flatMap { it.children }.firstOrNull { it.type == MSO_CLIENT_TEXTBOX }
            ?: return emptyList()
        val defaults = masterDefaults(master)
        val out = ArrayList<StyledBlock>()
        var role = -1
        var hasText = false
        var outlineRef = false
        var blocks = ArrayList<Pair<Rec, Rec?>>()
        var pending: Rec? = null
        fun close() {
            // 没紧跟样式原子的正文也得留下，否则一段字就这么丢了（实测样本里有这种排法）
            pending?.let { blocks.add(it to null); pending = null }
            if (role < 0 && blocks.isEmpty()) return
            val paras = ArrayList<StyledPara>()
            val def = defaults[role] ?: defaults[if (role <= 1) 1 else 2] ?: emptyList()
            // 母版正文哪一档写了字色就用哪一档：实测这份样本 level 0 没写字色，白字写在后一档。
            val bodyColor = defaults[1]?.firstNotNullOfOrNull { p ->
                p.second.takeIf { it.mask and C_FONT_COLOR != 0 }
            }
            for ((t, s) in blocks) paras.addAll(paraOf(t, s, codepage, def, fonts, bodyColor))
            if (paras.isEmpty() && outlineRef && !hasText) {
                // 本页只留了指针，正文在母版那份同角色占位符里
                master?.let { m ->
                    for (p in shapeTexts(m, codepage).filter { it.role == role })
                        if (p.text.isNotEmpty()) paras.add(StyledPara(
                            EffPara(0, -1, false, -1, -1, -1, -1, -1, -1, -1, true),
                            listOf(EffPiece(p.text, 0, false, false, false, false, false, null, null, -1, 0))))
                }
                out.add(StyledBlock(role, paras, true))
            } else if (paras.isNotEmpty()) out.add(StyledBlock(role, paras, false))
            role = -1; hasText = false; outlineRef = false; blocks = ArrayList(); pending = null
        }
        for (c in box.children) when (c.type) {
            TEXT_HEADER_ATOM -> { if (hasText || outlineRef) close(); role = field(c, 0) }
            TEXT_CHARS_ATOM, TEXT_BYTES_ATOM -> {
                hasText = true
                pending?.let { blocks.add(it to null) }
                pending = c
            }
            STYLE_TEXT_PROP_ATOM -> if (pending != null) { blocks.add(pending!! to c); pending = null }
            OUTLINE_TEXT_REF_ATOM -> outlineRef = true
            else -> Unit
        }
        if (hasText || outlineRef) close()
        return out
    }

    /**
     * 文本表里一段正文 → 已叠母版的段落。占位符形状只留指针时按这条取，样式仍走同角色母版默认。
     */
    fun slwtParas(b: SlwtBlock, codepage: Int, master: Rec?, fonts: List<String> = fonts(), styleRole: Int = b.role): List<StyledPara> {
        val defaults = masterDefaults(master)
        val own = defaults[b.role] ?: emptyList()
        val body = defaults[styleRole] ?: emptyList()
        val def = if (styleRole == b.role) own else {
            val merged = ArrayList<Pair<StyleRun, StyleRun>>()
            for (i in 0 until maxOf(own.size, body.size)) {
                val o = own.getOrNull(i)
                val d = body.getOrNull(i)
                val p = mergeSecondaryPara(o?.first, d?.first)
                val c = o?.second ?: d?.second
                if (p != null && c != null) merged.add(p to c)
            }
            merged
        }
        return paraOf(b.text, b.style, codepage, def, fonts,
            defaults[1]?.firstNotNullOfOrNull { p -> p.second.takeIf { it.mask and C_FONT_COLOR != 0 } })
    }

    private fun mergeSecondaryPara(own: StyleRun?, body: StyleRun?): StyleRun? {
        if (own == null) return body
        if (body == null) return own
        val vals = own.vals.toMutableMap()
        var mask = own.mask
        for (slot in intArrayOf(P_FLAGS, P_BULLET_CHAR, P_BULLET_FONT, P_BULLET_SIZE, P_BULLET_COLOR)) {
            if (!own.has(slot) && body.has(slot)) {
                mask = mask or slot
                body.vals[slot]?.let { vals[slot] = it }
            }
        }
        for (slot in intArrayOf(P_TEXT_OFFSET, P_BULLET_OFFSET)) {
            val current = vals[slot] ?: 0
            val wide = body.vals[slot]
            if (wide != null && current == 0) {
                vals[slot] = wide / 2
                mask = mask or slot
            }
        }
        return StyleRun(own.chars, own.indent, mask, vals, own.tabs, own.extra or body.extra)
    }

    /** 一条正文原子 + 它的样式原子 → 已叠母版的段落列表。 */
    private fun paraOf(t: Rec, s: Rec?, codepage: Int, def: List<Pair<StyleRun, StyleRun>>,
                       fonts: List<String>, colorDef: StyleRun? = null): List<StyledPara> {
        val runs = textRuns(t, s, codepage)
        val out = ArrayList<StyledPara>()
        var pieces = ArrayList<EffPiece>()
        var curPara: StyleRun? = null
        var level = 0
        fun defAt(lv: Int) = def.getOrNull(minOf(lv, maxOf(def.size - 1, 0)))
        for (rn in runs) {
            if (rn.para !== curPara) { curPara = rn.para; level = rn.level }
            val pair = defAt(level)
            val piece = effPiece(rn.text, rn.ch, pair?.second, fonts, colorDef)
            val last = pieces.lastOrNull()
            if (last != null && sameStyle(last, piece)) pieces[pieces.size - 1] = glued(last, piece)
            else pieces.add(piece)
            if (rn.text.endsWith('\r')) {
                out.add(StyledPara(effPara(curPara, pair?.first, level), pieces))
                pieces = ArrayList()
            }
        }
        if (pieces.isNotEmpty()) out.add(StyledPara(effPara(curPara, defAt(level)?.first, level), pieces))
        return out
    }

    private fun glued(a: EffPiece, b: EffPiece): EffPiece =
        EffPiece(a.text + b.text, a.sizePt, a.bold, a.italic, a.underline, a.strikethrough,
            a.shadow, a.color, a.fontName, a.fontIndex, a.superscript, a.inherited + b.inherited)

    /** 本页段落属性叠母版：掩码里出现过的槽才算本页给了值，其余取母版。 */
    private fun effPara(p: StyleRun?, def: StyleRun?, level: Int): EffPara {
        val dp = def?.takeIf { it.mask != 0 }
        var inh = 0
        /** 本页给了就用本页的；本页没给、母版有值才算一条「继承」。 */
        fun own(bit: Int, mine: Boolean): Boolean {
            if (mine) return true
            if (dp != null && dp.has(bit)) { inh++; return false }
            return false
        }
        val aOwn = own(P_ALIGN, p?.has(P_ALIGN) == true)
        val fOwn = own(P_FLAGS, p?.has(P_FLAGS) == true)
        val cOwn = own(P_BULLET_CHAR, p?.has(P_BULLET_CHAR) == true)
        val lOwn = own(P_LINE_SPACING, p?.has(P_LINE_SPACING) == true)
        val bOwn = own(P_SPACE_BEFORE, p?.has(P_SPACE_BEFORE) == true)
        val sOwn = own(P_SPACE_AFTER, p?.has(P_SPACE_AFTER) == true)
        val tOwn = own(P_TEXT_OFFSET, p?.has(P_TEXT_OFFSET) == true)
        val hOwn = own(P_BULLET_OFFSET, p?.has(P_BULLET_OFFSET) == true)
        val ffOwn = own(P_BULLET_FONT, p?.has(P_BULLET_FONT) == true)
        val fsOwn = own(P_BULLET_SIZE, p?.has(P_BULLET_SIZE) == true)
        return EffPara(level,
            if (aOwn) p?.align ?: -1 else dp?.align ?: -1,
            if (fOwn) p?.bulleted == true else dp?.bulleted ?: false,
            if (cOwn) p?.bulletChar ?: -1 else dp?.bulletChar ?: -1,
            if (lOwn) p?.lineSpacingType ?: -1 else dp?.lineSpacingType ?: -1,
            if (lOwn) p?.lineSpacingValue ?: -1 else dp?.lineSpacingValue ?: -1,
            if (bOwn) p?.spaceBefore ?: -1 else dp?.spaceBefore ?: -1,
            if (sOwn) p?.spaceAfter ?: -1 else dp?.spaceAfter ?: -1,
            if (tOwn) p?.textOffset ?: -1 else dp?.textOffset ?: -1,
            if (hOwn) p?.bulletOffset ?: -1 else dp?.bulletOffset ?: -1,
            p == null, inh,
            if (ffOwn) p?.bulletFont ?: -1 else dp?.bulletFont ?: -1,
            if (fsOwn) p?.bulletSize ?: -1 else dp?.bulletSize ?: -1)
    }

    private fun effPiece(text: String, c: StyleRun, def: StyleRun?, fonts: List<String>,
                         colorDef: StyleRun? = null): EffPiece {
        val d = def?.takeIf { it.mask != 0 }
        var inh = 0
        fun own(mine: Boolean, bit: Int): Boolean {
            if (mine) return true
            if (d != null && d.has(bit)) { inh++; return false }
            return false
        }
        val sizeOwn = own(c.fontSize > 0, C_FONT_SIZE)
        val flagsOwn = own(c.has(C_FLAGS), C_FLAGS)
        val idxOwn = own(c.fontIndex >= 0, C_FONT_INDEX)
        val colorOwn = own(c.has(C_FONT_COLOR), C_FONT_COLOR)
        val supOwn = own(c.has(C_SUPERSCRIPT), C_SUPERSCRIPT)
        val sizeFrom = if (sizeOwn) c else d ?: c
        val flags = if (flagsOwn) c.charFlags else d?.charFlags ?: 0
        val idx = if (idxOwn) c.fontIndex else d?.fontIndex ?: -1
        // 角色样式没写字色时退到母版正文（role 1）的字色：实测 customGeo.ppt 的母版把正文/标题
        // 字色都设成 0x01000000（按配色表第 0 档＝白），普通文本框（role 4）只靠这一档才不会丢白字。
        // 掩码里写了颜色但值是 0（解不出 ColorRef）也当没写，继续往上继承——实测 p17 的标题就是这种。
        val ownRef = if (colorOwn) c.fontColor else null
        val color = ownRef ?: d?.fontColor ?: colorDef?.takeIf { it.mask != 0 }?.fontColor
        return EffPiece(text, sizeFrom.fontSizePt,
            flags and 0x0001 != 0, flags and 0x0002 != 0, flags and 0x0004 != 0,
            flags and 0x0100 != 0, flags and 0x0010 != 0, color,
            fonts.getOrNull(if (idx >= 0) idx else -1), idx,
            if (supOwn) c.superscript else d?.superscript ?: 0, inh)
    }

    private fun sameStyle(a: EffPiece, b: EffPiece): Boolean =
        a.sizePt == b.sizePt && a.bold == b.bold && a.italic == b.italic && a.underline == b.underline &&
            a.strikethrough == b.strikethrough && a.shadow == b.shadow && a.fontIndex == b.fontIndex &&
            a.superscript == b.superscript && a.color?.rgb == b.color?.rgb &&
            a.color?.flag == b.color?.flag && a.color?.index == b.color?.index

    /** 页面尺寸（1/8 磅）。实测：DocumentAtom 正文第 0/4 字节就是片子的 sizeX/sizeY（备注页尺寸在 8/12）。 */
    fun pageSize(): IntArray {
        val da = all(DOCUMENT_ATOM).firstOrNull() ?: return intArrayOf(5760, 4320)
        val x = u32(da.start + 8)
        val y = u32(da.start + 12)
        return if (x > 0 && y > 0 && x < 0x400000 && y < 0x400000) intArrayOf(x, y) else intArrayOf(5760, 4320)
    }

    /** 一页的取词结果，带上找回的 `Slide`/`Notes` 容器与形状级正文（排版、合成 pptx 都要用）。 */
    class PageInfo(

        val no: Int, val slideId: Int, val refId: Int, val container: Rec?, val notesBox: Rec?,
        val shapes: List<ShapeText>,
        /** 文本表里本片的正文（占位符形状自己没带字时用它对位）。 */
        val textBlocks: List<SlwtBlock>,
        val title: String, val body: String, val notes: String
    ) {
        fun asText(): String = SlideText(no, slideId, title, body, notes).asText()
    }

    /**
     * 这页挂着的 EMF/WMF 图元里抠出来的文字，按形状顺序拼成一段（标了出处，模型知道是图表内容）。
     * 图元解不开或里面确实没字就返回空串——不编内容。
     */
    private fun metaTextFor(box: Rec?): String {
        if (box == null) return ""
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (sp in escherShapes(box)) {
            if (sp.isDeleted) continue
            for (idx in sp.fillBlipIndexes()) {
                val p = runCatching { pictureOf(idx) }.getOrNull() ?: continue
                if (p.type != BLIP_EMF && p.type != BLIP_WMF) continue
                val labels = com.example.myai.util.MetaText.labels(p.bytes)
                if (labels.isEmpty()) continue
                val body = labels.joinToString(" / ").take(600)
                if (body.isBlank() || !seen.add(body)) continue
                out.add("（图表「${sp.name().ifBlank { "图元" }}」内的文字）$body")
            }
        }
        return out.joinToString("\n")
    }

    fun slides(codepage: Int): List<SlideText> =
        pages(codepage).map { SlideText(it.no, it.slideId, it.title, it.body, it.notes) }

    /** 整份文稿的纯文本（喂模型 / 浏览附件用），带页码分节。 */
    fun plainText(codepage: Int): String =
        slides(codepage).joinToString("\n\n") { "第 ${it.no} 页\n${it.asText()}" }.trim()

    /** 文档级元数据 + 每张片子的文字，一次拿全。 */
    class Deck(val slides: List<SlideText>, val codepage: Int, val meta: PropSet?) {
        /** 喂模型 / 存附件用的整份文字，带页码分节。 */
        fun text(): String = slides.joinToString("\n\n") { "第 ${it.no} 页\n${it.asText()}" }.trim()
    }

}
