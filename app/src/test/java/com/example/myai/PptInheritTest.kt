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
 * 母版 → 页面继承层（`styledShape`/`masterOf`）的回归。
 *
 * 这层真正的风险有两个：一是「叠完母版后字有没有丢」，二是「母版找没找对」，
 * 所以主测项是拼回去和 `shapeTexts` 逐字相等，外加从母版补到的值必须真的存在。
 */
class PptInheritTest {

    private val dir = System.getenv("MYAI_CFB_SAMPLES")?.takeIf { it.isNotBlank() }
        ?: "E:/AndroidProject/myai/.scratch/samples"

    private fun note(tag: String, text: String) =
        File("E:/AndroidProject/myai/.scratch/inherit-$tag.txt").writeText(text)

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

    private fun codepage(f: File): Int =
        PropSet.read(CompoundFile.open(f.readBytes()), "5" + "SummaryInformation")?.codepage ?: 936

    private fun flat(s: String): String = s.filterNot { it.isWhitespace() }

    /** 制表 0x09、退格 0x08、软回车 0x0B、分页 0x0C 都是正文里合法的字符，只有别的是垃圾。 */
    private fun junkCtrl(s: String): Boolean =
        s.any { it.code < 0x20 && it.code !in setOf(0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D) }

    /** 母版能不能找对：[MS-PPT] 的 rhMaster 带最高位表示「用默认母版」，剩下才是页号。 */
    @Test
    fun mastersResolveToContainersWithStyles() {
        var pages = 0
        var withMaster = 0
        var masterHasStyles = 0
        var bySheetId = 0
        val perFile = ArrayList<String>()
        val bad = ArrayList<String>()
        for (f in samples()) {
            val ppt = open(f)
            val cp = codepage(f)
            var fp = 0
            var fm = 0
            var fsm = 0
            for (pg in ppt.pages(cp)) {
                pages++; fp++
                val m = ppt.masterOf(pg) ?: continue
                withMaster++; fm++
                val sa = pg.container?.direct(PptBinary.SLIDE_ATOM)?.firstOrNull()
                if (sa != null && ppt.field(sa, 12) >= 0) bySheetId++
                val has = ppt.all(PptBinary.TX_MASTER_STYLE_ATOM).any { it.start >= m.start && it.start < m.end }
                if (has) { masterHasStyles++; fsm++ } else if (bad.size < 6)
                    bad.add("${f.name} 第 ${pg.no} 页母版 @${m.start} 无样式原子")
            }
            perFile.add("${f.name} $fp 页/$fm 有母版/$fsm 带样式")
        }
        note("master", "片子 $pages 页，解出母版 $withMaster，其中带 TxMasterStyleAtom $masterHasStyles，" +
            "按页号显式指的 $bySheetId\n" + perFile.joinToString("\n") + "\n出格: " + bad.joinToString(" | ") + "\n")
        assertTrue("几乎没片子（$pages）", pages > 40)
        assertTrue("母版大多接不上（$withMaster/$pages）", withMaster >= pages * 0.95)
        assertTrue("接上的母版大多没有样式（$masterHasStyles/$withMaster）", masterHasStyles >= withMaster * 0.95)
        assertEquals("有母版却解不出层级：\n" + bad.joinToString("\n"), 0, bad.size)
    }

    /** 叠完母版不能把字弄丢：每个形状拼回去必须和 shapeTexts 逐字（忽略空白）相等。 */
    @Test
    fun styledTextMatchesPlainExtraction() {
        var shapes = 0
        var blocks = 0
        var paras = 0
        var inheritBlocks = 0
        var refOnly = 0
        val bad = ArrayList<String>()
        for (f in samples()) {
            val ppt = open(f)
            val cp = codepage(f)
            for (pg in ppt.pages(cp)) {
                val master = ppt.masterOf(pg)
                val plain = flat(pg.shapes.joinToString("") { it.text })
                val styled = StringBuilder()
                val seen = HashSet<PptBinary.Rec>()
                for (st in pg.shapes) {
                    val sp = st.shape ?: continue
                    if (!seen.add(sp)) continue
                    shapes++
                    val box = (sp.children + sp.children.flatMap { it.children })
                        .firstOrNull { it.type == PptBinary.MSO_CLIENT_TEXTBOX }
                    if (box != null && box.children.any { it.type == PptBinary.OUTLINE_TEXT_REF_ATOM } &&
                        box.children.none { it.type == PptBinary.TEXT_CHARS_ATOM || it.type == PptBinary.TEXT_BYTES_ATOM }) refOnly++
                    for (b in ppt.styledShape(sp, cp, master)) {
                        blocks++
                        paras += b.paras.size
                        if (b.inherited) inheritBlocks++
                        styled.append(b.text)
                    }
                }
                val a = flat(styled.toString())
                if (a != plain && bad.size < 8)
                    bad.add("${f.name} 第 ${pg.no} 页：样式拼回 ${a.length} 字 ≠ 原文 ${plain.length} 字")
            }
        }
        note("text", "形状 $shapes 个 / 文本块 $blocks 块 / 段落 $paras，其中整块继承自母版 $inheritBlocks 块，" +
            "只有 OutlineTextRef 的形状 $refOnly 个，不等 ${bad.size}\n" + bad.joinToString("\n") + "\n")
        assertTrue("形状太少（$shapes）", shapes > 120)
        assertEquals("拼回的原图和裸抽取对不上：\n" + bad.joinToString("\n"), 0, bad.size)
        if (refOnly > 0) assertTrue("有只留指针的占位符却没回捞母版正文（$inheritBlocks/$refOnly）", inheritBlocks > 0)
    }

    /** 继承必须真的补到东西：多数片段有字号，且从母版补上的属性确实存在。 */
    @Test
    fun inheritedDefaultsFillTheBlanks() {
        var pieces = 0
        var sized = 0
        var bold = 0
        var colored = 0
        var named = 0
        var bulleted = 0
        var aligned = 0
        var inhPieces = 0
        var inhProps = 0
        var inhParas = 0
        var inhParaProps = 0
        val sizes = HashMap<Int, Int>()
        val titles = ArrayList<Int>()
        val bodies = ArrayList<Int>()
        val bad = ArrayList<String>()
        for (f in samples()) {
            val ppt = open(f)
            val cp = codepage(f)
            for (pg in ppt.pages(cp)) {
                val master = ppt.masterOf(pg)
                for (st in pg.shapes) {
                    val sp = st.shape ?: continue
                    for (b in ppt.styledShape(sp, cp, master)) {
                        if (b.inherited) continue
                        for (p in b.paras) {
                            if (p.para.inherited > 0) { inhParas++; inhParaProps += p.para.inherited }
                            if (p.para.align in 0..6) aligned++
                            if (p.para.bulleted || p.para.bulletChar >= 0) bulleted++
                            if (p.para.align > 6) bad.add("${f.name} 第 ${pg.no} 页 对齐 ${p.para.align}")
                            if (p.para.level < 0) bad.add("${f.name} 第 ${pg.no} 页 层级 ${p.para.level}")
                            for (pc in p.pieces) {
                                pieces++
                                if (pc.inherited > 0) { inhPieces++; inhProps += pc.inherited }
                                if (junkCtrl(pc.text)) bad.add("${f.name} 片段有控制符 ${pc.text.take(4).map { c -> c.code }}")
                                if (pc.text.isEmpty()) bad.add("${f.name} 空片段")
                                if (pc.sizePt > 0) {
                                    sized++
                                    sizes[pc.sizePt] = (sizes[pc.sizePt] ?: 0) + 1
                                    if (pc.sizePt > 400) bad.add("${f.name} 字号 ${pc.sizePt}")
                                    if (b.role <= 1) titles.add(pc.sizePt) else bodies.add(pc.sizePt)
                                }
                                if (pc.bold) bold++
                                if (pc.color != null) colored++
                                if (pc.fontName != null) named++
                            }
                        }
                    }
                }
            }
        }
        val tAvg = if (titles.isEmpty()) 0.0 else titles.average()
        val bAvg = if (bodies.isEmpty()) 0.0 else bodies.average()
        note("style", "片段 $pieces：带字号 $sized 粗 $bold 有色 $colored 有字体名 $named；" +
            "段落：带对齐 $aligned 带项目符号 $bulleted\n" +
            "从母版补到：片段 $inhPieces 个/$inhProps 项，段落 $inhParas 个/$inhParaProps 项\n" +
            "字号分布: " + sizes.entries.sortedByDescending { it.value }.take(12)
                .joinToString(" ") { "${it.key}pt×${it.value}" } + "\n" +
            "标题均字号 %.1f（%d）正文均字号 %.1f（%d）出格 ${bad.size}\n".format(tAvg, titles.size, bAvg, bodies.size) +
            "出格: " + bad.take(8).joinToString(" | ") + "\n")
        assertTrue("片段太少（$pieces）", pieces > 400)
        assertTrue("大多数字段没字号（$sized/$pieces）", sized >= pieces * 0.7)
        assertTrue("母版默认一次都没补上（片段 $inhPieces 段落 $inhParas）", inhPieces > 0 && inhParas > 0)
        assertTrue("一个粗体都没有（$bold）", bold > 30)
        assertTrue("没有项目符号（$bulleted）", bulleted > 20)
        assertTrue("标题不比正文大（$tAvg vs $bAvg）", titles.isNotEmpty() && bAvg > 0 && tAvg >= bAvg)
        assertEquals("值出格：\n" + bad.take(8).joinToString("\n"), 0, bad.size)
    }

    /** 版式尺子：TextRulerAtom 解出来的层级数、边距得落在能用的范围里。 */
    @Test
    fun rulersCarryUsableIndents() {
        var atoms = 0
        var withLevels = 0
        var withMargins = 0
        var maxMargin = 0
        val bad = ArrayList<String>()
        for (f in samples()) {
            val ppt = open(f)
            for (r in ppt.all(PptBinary.TEXT_RULER_ATOM)) {
                atoms++
                val ru = ppt.rulerOf(r)
                if (ru.levels in 1..32) withLevels++ else bad.add("${f.name} @${r.start} 层级 ${ru.levels}")
                val mx = ru.leftMarginUnits.filter { it >= 0 }.maxOrNull() ?: -1
                if (mx > 0) withMargins++
                if (mx > maxMargin) maxMargin = mx
                for (m in ru.leftMarginUnits) if (m > 100000) bad.add("${f.name} @${r.start} 边距 $m")
                for (h in ru.hangingUnits) if (h > 100000) bad.add("${f.name} @${r.start} 悬挂 $h")
            }
        }
        note("ruler", "尺子原子 $atoms 条：层级合法 $withLevels 带正边距 $withMargins，最大边距 $maxMargin（1/8 磅）\n" +
            "出格: " + bad.take(8).joinToString(" | ") + "\n")
        assertTrue("几乎没尺子原子（$atoms）", atoms > 10)
        assertTrue("层级大多不合法（$withLevels/$atoms）", withLevels >= atoms * 0.9)
        assertTrue("一个正边距都没有（$withMargins/$atoms）", withMargins > atoms * 0.5)
        assertTrue("边距大得离谱（$maxMargin）", maxMargin < 20000)
        assertEquals("尺子值出格：\n" + bad.joinToString("\n"), 0, bad.size)
    }
}
