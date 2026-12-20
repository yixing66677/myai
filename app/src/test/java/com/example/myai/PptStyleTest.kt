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
 * [MS-PPT] 文本样式层（2.9.14 StyleTextPropAtom / 2.9.21 TxMasterStyleAtom / 2.6.3 字体表）的回归。
 *
 * 属性表的槽序不等于掩码位号序，这一条只有靠「整条记录是否严丝合缝读完」才验得出来，
 * 所以主测项就是零残留；其余测的是解出来的值落在规范给的范围内。
 */
class PptStyleTest {

    private val dir = System.getenv("MYAI_CFB_SAMPLES")?.takeIf { it.isNotBlank() }
        ?: "E:/AndroidProject/myai/.scratch/samples"

    /** 各测项各写各的统计文件，否则几个测项会互相截掉对方的量测记录。 */
    private fun note(tag: String, text: String) =
        File("E:/AndroidProject/myai/.scratch/style-$tag.txt").writeText(text)

    private fun samples(): List<File> {
        val d = File(dir)
        assumeTrue("没有样本目录 $dir，跳过", d.isDirectory)
        val files = d.listFiles { f -> f.name.endsWith(".ppt") }?.sortedBy { f -> f.name } ?: emptyList()
        assumeTrue("样本目录里没有 .ppt，跳过", files.isNotEmpty())
        return files
    }

    private fun open(f: File): PptBinary {
        val ppt = PptBinary.open(CompoundFile.open(f.readBytes()))
        assertTrue("${f.name} 没有 PowerPoint Document 流", ppt != null)
        return ppt!!
    }

    /** 文档代码页在 SummaryInformation 里，正文原子按它解 ANSI 字节。 */
    private fun codepage(f: File): Int =
        PropSet.read(CompoundFile.open(f.readBytes()), "5" + "SummaryInformation")?.codepage ?: 936

    /** 每条样式原子配上它前面那条正文原子的字符数（样式只管前面那段字，这是 [MS-PPT] 的排列约定）。 */
    private fun styleAtoms(ppt: PptBinary): List<Pair<PptBinary.Rec, Int>> {
        val out = ArrayList<Pair<PptBinary.Rec, Int>>()
        fun walk(r: PptBinary.Rec) {
            var lastSize = -1
            for (c in r.children) {
                when (c.type) {
                    PptBinary.TEXT_CHARS_ATOM -> lastSize = c.len / 2
                    PptBinary.TEXT_BYTES_ATOM -> lastSize = c.len
                    PptBinary.STYLE_TEXT_PROP_ATOM -> if (lastSize >= 0) out.add(c to lastSize)
                    else -> Unit
                }
                if (c.isContainer) walk(c)
            }
        }
        ppt.roots.forEach { walk(it) }
        return out
    }

    /** 正文 + 样式必须把整条原子吃完，且两组 run 各自覆盖到正文字符数（多一个回车是规范认可的）。 */
    @Test
    fun styleAtomsFrameExactly() {
        var atoms = 0
        var clean = 0
        var covered = 0
        var withExtra = 0
        val bad = ArrayList<String>()
        val extraBits = HashMap<Int, Int>()
        for (f in samples()) {
            val ppt = open(f)
            for ((r, size) in styleAtoms(ppt)) {
                atoms++
                val ss = ppt.styles(r, size)
                if (ss.leftover == 0) clean++ else if (bad.size < 8)
                    bad.add("${f.name} @${r.start} size=$size 剩 ${ss.leftover}/${r.len} 段${ss.paras.size} 字${ss.chars.size}")
                if (ss.coveredParas in setOf(size, size + 1) && ss.coveredChars in setOf(size, size + 1)) covered++
                for (s in ss.paras) if (s.extra != 0) {
                    withExtra++; extraBits[0x1000000 or s.extra] = (extraBits[0x1000000 or s.extra] ?: 0) + 1
                }
                for (s in ss.chars) if (s.extra != 0) {
                    withExtra++; extraBits[0x2000000 or s.extra] = (extraBits[0x2000000 or s.extra] ?: 0) + 1
                }
            }
        }
        note("frame", "样式原子 $atoms 条，零残留 $clean，字符数对上正文 $covered，带未定义位 $withExtra\n" +
            "未定义位分布: " + extraBits.entries.sortedByDescending { it.value }.take(12)
                .joinToString(" ") { "${if (it.key and 0x1000000 != 0) "段" else "字"}%06X×%d".format(it.key and 0xFFFFFF, it.value) } + "\n")
        assertTrue("样式原子太少（$atoms）", atoms > 300)
        assertEquals("有原子读完还剩下字节：\n" + bad.joinToString("\n"), 0, bad.size)
        assertTrue("字符数对不上正文的太多（$covered/$atoms）", covered >= atoms * 0.99)
    }

    /** 解出来的值必须落在规范给的范围里——越界就是槽序错了，光看零残留看不出来。 */
    @Test
    fun styleValuesStayInSpecRanges() {
        var runs = 0
        var sized = 0
        var aligned = 0
        var bulleted = 0
        val bad = ArrayList<String>()
        val sizes = HashMap<Int, Int>()
        for (f in samples()) {
            val ppt = open(f)
            for ((r, size) in styleAtoms(ppt)) {
                val ss = ppt.styles(r, size)
                for (p in ss.paras) {
                    runs++
                    if (p.align >= 0) {
                        aligned++
                        if (p.align > 6) bad.add("${f.name} @${r.start} 对齐 ${p.align}")
                    }
                    if (p.bulleted || p.bulletChar >= 0) bulleted++
                    if (p.bulletChar >= 0 && p.bulletChar < 0x20) bad.add("${f.name} @${r.start} 项目符号 ${p.bulletChar}")
                    if (p.indent !in -1..31) bad.add("${f.name} @${r.start} 层级 ${p.indent}")
                    for (t in p.tabs) if (t[1] > 3) bad.add("${f.name} @${r.start} 制表位类型 ${t[1]}")
                }
                for (c in ss.chars) {
                    runs++
                    if (c.fontSize > 0) {
                        sized++
                        sizes[c.fontSize] = (sizes[c.fontSize] ?: 0) + 1
                        if (c.fontSize > 1000) bad.add("${f.name} @${r.start} 字号 ${c.fontSize}")
                    }
                }
            }
        }
        note("values", "样式 run $runs 条：带字号 $sized 带对齐 $aligned 带项目符号 $bulleted，出格 ${bad.size}\n" +
            "字号分布: " + sizes.entries.sortedByDescending { it.value }.take(12)
                .joinToString(" ") { "${it.key}pt×${it.value}" } + "\n" +
            "出格样本: " + bad.take(10).joinToString(" | ") + "\n")
        assertTrue("带字号的太少（$sized）", sized > 200)
        assertTrue("带对齐的太少（$aligned）", aligned > 100)
        assertTrue("一个项目符号都没有（$bulleted）", bulleted > 20)
        // 增量存盘的坏文件里整条原子可能是垃圾（2cade @87196），所以按千分之二的容忍度算，不要求绝对零
        assertTrue("值出格的太多（${bad.size}/$runs）：\n" + bad.take(8).joinToString("\n"), bad.size * 500 <= runs)
    }

    /** 母版默认样式：层级数在 1–32，字号/对齐同正文口径。 */
    @Test
    fun masterStylesCarryDefaults() {
        var atoms = 0
        var levels = 0
        var sized = 0
        var bulleted = 0
        val bad = ArrayList<String>()
        for (f in samples()) {
            val ppt = open(f)
            for (r in ppt.all(PptBinary.TX_MASTER_STYLE_ATOM)) {
                atoms++
                val ms = ppt.masterStyles(r)
                if (ms.isEmpty()) { if (bad.size < 8) bad.add("${f.name} @${r.start} 正文长度 ${r.len} 解不出层级"); continue }
                levels += ms.size
                if (ms.size > 32) bad.add("${f.name} @${r.start} 层级 ${ms.size}")
                for ((p, c) in ms) {
                    if (c.fontSize > 0) sized++
                    if (p.bulleted || p.bulletChar >= 0) bulleted++
                    if (p.align in 0..6 || p.align == -1) Unit else bad.add("${f.name} @${r.start} 母版对齐 ${p.align}")
                }
            }
        }
        note("master", "母版样式 $atoms 条 / $levels 层级，带字号 $sized 带项目符号 $bulleted\n")
        assertTrue("一条母版样式都没有", atoms > 10)
        assertTrue("层级比 32 还多", levels <= atoms * 32)
        assertTrue("母版默认字号一个都没有（$sized/$levels）", sized > levels * 0.3)
        assertTrue("母版里没有一处项目符号（$bulleted）", bulleted > 0)
        assertEquals("母版样式不拢：\n" + bad.take(8).joinToString("\n"), 0, bad.size)
    }

    /** 字体表：名字得是可见字符，且样式里的 fontIndex 大多指得到。 */
    @Test
    fun fontTablePointsFromStyleIndices() {
        var files = 0
        var refs = 0
        var hit = 0
        val bad = ArrayList<String>()
        for (f in samples()) {
            val ppt = open(f)
            val fonts = ppt.fonts()
            if (fonts.isEmpty()) continue
            files++
            for (n in fonts) if (n.isEmpty() || n.any { it.code < 0x20 }) bad.add("${f.name} 字体名「$n」")
            for ((r, size) in styleAtoms(ppt))
                for (c in ppt.styles(r, size).chars) {
                    if (c.fontIndex < 0) continue
                    refs++
                    if (c.fontIndex < fonts.size) hit++
                }
        }
        note("fonts", "有字体表的样本 $files 份，fontIndex 引用 $refs 命中 $hit\n")
        assertTrue("认不出几份字体表（$files）", files > 3)
        assertTrue("fontIndex 大多指不到字体（$hit/$refs）", hit >= refs * 0.9)
        assertEquals("字体名里有控制字符：\n" + bad.take(6).joinToString("\n"), 0, bad.size)
    }

    /** 形状子树里第一对「正文原子 + 紧跟其后的样式原子」，外加未清洗的原始串（样式 run 是按原字符数切的）。 */
    private fun firstTextAtom(ppt: PptBinary, sp: PptBinary.Rec, codepage: Int):
            Triple<PptBinary.Rec, PptBinary.Rec?, String>? {
        val kids = sp.children
        for (i in kids.indices) {
            val t = kids[i]
            if (t.type == PptBinary.TEXT_CHARS_ATOM || t.type == PptBinary.TEXT_BYTES_ATOM)
                return Triple(t, kids.getOrNull(i + 1)?.takeIf { it.type == PptBinary.STYLE_TEXT_PROP_ATOM }, ppt.rawTextOf(t, codepage))
        }
        for (c in kids) {
            if (!c.isContainer) continue
            firstTextAtom(ppt, c, codepage)?.let { return it }
        }
        return null
    }

    /** 切片段：拼回去必须逐字符等于原正文，且标题字号普遍大于正文——继承链一旦接反这条立刻炸。 */
    @Test
    fun textRunsRebuildTheParagraphs() {
        var blocks = 0
        var runsWithSize = 0
        val titles = ArrayList<Int>()
        val bodies = ArrayList<Int>()
        val bad = ArrayList<String>()
        for (f in samples()) {
            val ppt = open(f)
            for (pg in ppt.pages(codepage(f))) {
                for (st in pg.shapes) {
                    val box = st.shape ?: continue
                    val found = firstTextAtom(ppt, box, codepage(f)) ?: continue
                    val (textRec, styleRec, raw) = found
                    val runs = ppt.textRuns(textRec, styleRec, codepage(f))
                    if (runs.isEmpty()) { if (bad.size < 6) bad.add("${f.name} 第 ${pg.no} 页角色${st.role}：有正文却切不出片段"); continue }
                    blocks++
                    val joined = runs.joinToString("") { it.text }
                    if (joined != raw && bad.size < 6)
                        bad.add("${f.name} 第 ${pg.no} 页角色${st.role}：拼回 ${joined.length} 字 ≠ 正文 ${raw.length} 字「${raw.take(24)}」")
                    val main = runs.maxByOrNull { it.text.length } ?: continue
                    if (main.sizePt > 0) {
                        runsWithSize++
                        if (st.role <= 1) titles.add(main.sizePt) else bodies.add(main.sizePt)
                    }
                }
            }
        }
        val tAvg = if (titles.isEmpty()) 0.0 else titles.average()
        val bAvg = if (bodies.isEmpty()) 0.0 else bodies.average()
        note("runs", "切片块 $blocks 块，主片段带字号 $runsWithSize；标题均字号 %.1f（%d 例）正文均字号 %.1f（%d 例）\n"
            .format(tAvg, titles.size, bAvg, bodies.size))
        assertTrue("切不出几块（$blocks）", blocks > 60)
        assertTrue("带字号的片段太少（$runsWithSize/$blocks）", runsWithSize > blocks * 0.6)
        assertEquals("切片拼不回正文：\n" + bad.joinToString("\n"), 0, bad.size)
        assertTrue("标题不比正文大（$tAvg vs $bAvg）", titles.isNotEmpty() && bAvg > 0 && tAvg >= bAvg)
    }
}
