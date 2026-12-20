package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.PptBinary
import com.example.myai.util.PropSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * [MS-ODRAW] 形状层的回归：属性表分帧、矩形口径、组坐标折算、blip 索引、颜色读法。
 *
 * 每条断言的口径都是从 10 份真 .ppt 上量出来的（见 `.scratch/` 里的探针记录），
 * 不是照抄规范——规范里 PowerPoint 自己的 `F010/F00F` 长度、单位、组坐标都得实测确认。
 */
class PptShapeTest {

    private val dir = System.getenv("MYAI_CFB_SAMPLES")?.takeIf { it.isNotBlank() }
        ?: "E:/AndroidProject/myai/.scratch/samples"
    private val dump = File("E:/AndroidProject/myai/.scratch/shape2.txt")

    private fun samples(): List<File> {
        val d = File(dir)
        assumeTrue("没有样本目录 $dir，跳过", d.isDirectory)
        val files = d.listFiles { f -> f.name.endsWith(".ppt") }?.sortedBy { f -> f.name } ?: emptyList()
        assumeTrue("样本目录里没有 .ppt，跳过", files.isNotEmpty())
        return files
    }

    private fun open(f: File): Pair<CompoundFile, PptBinary> {
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf)
        assertTrue("${f.name} 没有 PowerPoint Document 流", ppt != null)
        return cf to ppt!!
    }

    /**
     * 全文档的形状。形状只挂在 `Slide`/`Notes`/`MainMaster` 容器下面——`Document` 容器肚子里没有形状
     * （顶层是散装兄弟，实测 23884 的 2826 个 F004 全在片子里），所以按容器类型收一遍。
     */
    private fun shapesIn(ppt: PptBinary): List<PptBinary.EscherShape> =
        (ppt.all(PptBinary.SLIDE) + ppt.all(PptBinary.NOTES) + ppt.all(PptBinary.MAIN_MASTER))
            .flatMap { ppt.escherShapes(it) }

    /** 属性表不得越界：条数取自记录头，复杂数据必须留在记录里面。同表重复属性号只算一次（实测有）。 */
    @Test
    fun propTablesFrameInsideTheirRecord() {
        var tables = 0
        var props = 0
        var complexProps = 0
        var clipped = 0
        var dup = 0
        val bad = ArrayList<String>()
        for (f in samples()) {
            val (_, ppt) = open(f)
            for (r in ppt.all(PptBinary.MSO_OPT)) {
                tables++
                val t = ppt.foptOf(r)
                val n = r.instance
                if (n * 6 > r.len) {
                    clipped++   // 记录本身被截断（增量存盘的残留），条数只能就着长度取
                    continue
                }
                val got = t.first.size + t.second.size
                if (got > n) bad.add("${f.name} @${r.start} 声明 $n 条，解出 $got 条")
                if (got < n) dup++
                val used = n * 6 + t.third.values.sumOf { it.size }
                if (used > r.len) bad.add("${f.name} @${r.start} 复杂数据越过记录末尾：$used > ${r.len}")
                props += got
                complexProps += t.third.size
            }
        }
        dump.appendText("属性表 $tables 个，截断 $clipped 个，重复属性号 $dup 个，简单/blip 属性 $props 条，复杂属性 $complexProps 条\n")
        assertTrue("属性表太少（$tables），测不出东西", tables > 800)
        assertEquals("有属性表分帧不拢：\n" + bad.take(8).joinToString("\n"), 0, bad.size)
        assertTrue("复杂属性一个都没解出来（0/$props）", complexProps > 20)
    }

    /** 绝大多数形状要有矩形，且矩形落在页面量级内——单位（1/8 磅）错了这条立刻炸。 */
    @Test
    fun rectsStayInPageScale() {
        var shapes = 0
        var withRect = 0
        var flipped = 0
        val out = ArrayList<String>()
        val sizes = HashMap<IntArray, Int>()
        for (f in samples()) {
            val (_, ppt) = open(f)
            val pg = ppt.pageSize()
            sizes[pg] = (sizes[pg] ?: 0) + 1
            for (s in shapesIn(ppt)) {
                if (s.isDeleted) continue
                shapes++
                if (!s.hasRect) continue
                withRect++
                if (s.isFlipped) flipped++
                val b = s.boundsUnits()
                val far = b[0] < -pg[0] || b[1] < -pg[1] || b[2] > 2 * pg[0] || b[3] > 2 * pg[1] ||
                    b[2] < b[0] || b[3] < b[1] ||
                    b[2] - b[0] > 4 * pg[0] || b[3] - b[1] > 4 * pg[1]
                if (far) out.add("${f.name} 形状 ${s.id} 矩形 ${listOf(s.left, s.top, s.right, s.bottom).joinToString()} 页面 ${pg.joinToString()}")
            }
        }
        dump.writeText("页面尺寸分布: " + sizes.entries.joinToString { it.key.joinToString("×") + "→" + it.value } +
            "，反写锚点 $flipped 个\n")
        assertTrue("形状太少（$shapes）", shapes > 200)
        assertTrue("有矩形的太少（$withRect/$shapes）", withRect > shapes * 0.9)
        assertEquals("有矩形跑到页面量级外面：\n" + out.take(8).joinToString("\n"), 0, out.size)
    }

    /**
     * 组坐标折算：挂在某个组名下的子形状，矩形必须落在组自己的矩形里。
     *
     * 父子关系用走树记下的 [PptBinary.EscherShape.groupId]——[MS-ODRAW] 里组和成员是**兄弟**记录，
     * 按字节区间套永远套不出父子（这一点实测过）。
     */
    @Test
    fun groupChildrenStayInsideTheirGroup() {
        var groups = 0
        var children = 0
        val bad = ArrayList<String>()
        for (f in samples()) {
            val (_, ppt) = open(f)
            val all = shapesIn(ppt)
            val byId = HashMap<Int, PptBinary.EscherShape>()
            for (g in all) if (g.isGroup && g.hasRect) byId[g.id] = g
            val used = HashSet<Int>()
            for (k in all) {
                if (k.groupId < 0 || !k.hasRect) continue
                val g = byId[k.groupId] ?: continue
                used.add(g.id)
                children++
                val pad = 32L  // 1/8 磅 → 4 磅的容差，非等比缩放后取整不会超这么多
                val gb = g.boundsUnits()
                val kb = k.boundsUnits()
                if (kb[0].toLong() < gb[0] - pad || kb[1].toLong() < gb[1] - pad ||
                    kb[2].toLong() > gb[2] + pad || kb[3].toLong() > gb[3] + pad
                ) {
                    bad.add("${f.name} 子 ${kb.joinToString()} 出组 ${gb.joinToString()}（组 ${g.id}）")
                }
            }
            groups += used.size
        }
        dump.appendText("带成员的组 $groups 个，组内子形状 $children 个\n")
        assertTrue("套不到几个组（$groups）", groups > 3)
        assertTrue("组里没有子形状（$children）", children > 10)
        assertEquals("有子形状没被折算进组：\n" + bad.take(8).joinToString("\n"), 0, bad.size)
    }

    /** 占位符：`F011 → OEPlaceholderAtom` 的 gpz 必须是 [MS-PPT] 认的那些值。 */
    @Test
    fun placeholdersReadKnownTypes() {
        val known = setOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13)
        var ph = 0
        var ok = 0
        val hist = HashMap<Int, Int>()
        for (f in samples()) {
            val (_, ppt) = open(f)
            for (s in shapesIn(ppt)) {
                if (s.phType < 0) continue
                ph++
                hist[s.phType] = (hist[s.phType] ?: 0) + 1
                if (s.phType in known) ok++
            }
        }
        dump.appendText("gpz 分布: " + hist.entries.sortedBy { it.key }.joinToString { "${it.key}×${it.value}" } + "\n占位符 $ph 个，认得 $ok 个\n")
        assertTrue("一个占位符都没找到", ph > 20)
        assertTrue("gpz 大多不认识: $hist", ok >= ph * 0.95)
    }

    /** 图片：形状带的 blipIndex 要能翻成 Pictures 流里真正的图，而且魔数对得上。 */
    @Test
    fun blipIndicesResolveToRealPictures() {
        var refs = 0
        var hit = 0
        var magic = 0
        val miss = ArrayList<String>()
        for (f in samples()) {
            val (_, ppt) = open(f)
            val total = ppt.pictures().size
            if (total == 0) continue
            for (s in shapesIn(ppt)) {
                if (s.blipIndex <= 0) continue
                refs++
                val p = ppt.pictureOf(s.blipIndex)
                if (p == null || p.bytes.isEmpty()) {
                    if (miss.size < 8) miss.add("${f.name} 索引 ${s.blipIndex} 流里 ${total} 张→没找到")
                    continue
                }
                hit++
                val b = p.bytes
                val looks = when (p.type) {
                    PptBinary.BLIP_PNG -> b.size > 4 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte()
                    PptBinary.BLIP_JPEG -> b.size > 2 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()
                    PptBinary.BLIP_WMF, PptBinary.BLIP_EMF -> b.size > 8
                    else -> b.isNotEmpty()
                }
                if (looks) magic++
            }
        }
        dump.appendText("blip 引用 $refs 命中 $hit 魔数对 $magic\n")
        assertTrue("没有形状引用图片（$refs）", refs > 10)
        assertTrue("命中太少（$hit/$refs）", hit >= refs * 0.9)
        assertEquals("魔数不对（说明剥头的口径错了）：命中 $hit，对 $magic", hit, magic)
    }

    /**
     * 颜色：实测标志位只有 0x00（直接 RGB）、0x08（调色板索引）、0x10（配色方案索引）三种，
     * 索引色占大头（母版/主题色都是索引）。这条钉住「每个色值属性都能解出 ColorRef、
     * 标志位不越出这三种」，具体 RGB 留给 #97 合成时查 `ColorMap`。
     */
    @Test
    fun colorsDecodeToRefs() {
        var seen = 0
        var direct = 0
        var indexed = 0
        val flags = HashMap<Int, Int>()
        val bad = ArrayList<String>()
        for (f in samples()) {
            val (_, ppt) = open(f)
            for (s in shapesIn(ppt))
                for (id in intArrayOf(PptBinary.P_FILL_COLOR, PptBinary.P_LINE_COLOR, PptBinary.P_FILL_BACK_COLOR)) {
                    val c = s.colorOf(id) ?: continue
                    seen++
                    flags[c.flag] = (flags[c.flag] ?: 0) + 1
                    if (c.indexed) indexed++ else direct++
                    if (c.flag !in setOf(0, 0x08, 0x10)) bad.add("${f.name} 形状 ${s.id} 色值标志 %02X".format(c.flag))
                    if (!c.indexed && c.rgb !in 0..0xFFFFFF) bad.add("${f.name} 形状 ${s.id} 直接色越界 ${c.rgb}")
                }
        }
        dump.appendText("颜色属性 $seen 个：直接 $direct 索引 $indexed 标志分布 $flags\n")
        assertTrue("颜色属性太少（$seen）", seen > 100)
        assertTrue("一个直接色都没有（$direct/$seen）", direct > 0)
        assertTrue("一个索引色都没有（$indexed/$seen）", indexed > 0)
        assertEquals("颜色标志位没见过：\n" + bad.take(8).joinToString("\n"), 0, bad.size)
    }

    /** 文本形状的角色不能因为加了形状层而丢（和 [PptTextTest] 互相咬住）。 */
    @Test
    fun shapeTextsStillLineUp() {
        var pages = 0
        var textShapes = 0
        for (f in samples()) {
            val (cf, ppt) = open(f)
            val cp = PropSet.read(cf, 5.toChar().toString() + "SummaryInformation")?.codepage ?: 0
            for (p in ppt.pages(cp)) {
                pages++
                textShapes += p.shapes.size
                val withRect = ppt.escherShapes(p.container).count { it.hasRect }
                if (p.shapes.isNotEmpty())
                    assertTrue("${f.name} 第 ${p.no} 页有字却没矩形", withRect > 0)
            }
        }
        assertTrue("页数太少（$pages）", pages > 20)
        assertTrue("带字形状太少（$textShapes）", textShapes > 60)
    }
}
