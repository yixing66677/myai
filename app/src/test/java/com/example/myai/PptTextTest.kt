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
 * .ppt 逐页取词的实测回归（样本同 [CompoundFileTest]，是 apache/poi test-data 里真存盘的文件）。
 *
 * 断言分两类：一类钉住「这份文件的第几页有这句话」——都是探针在真样本上读出、再和
 * 元数据里的标题/作者互相印证过的；另一类是通用不变量（不丢字、控制符不外泄、
 * 页序与幻灯片文本表一致），防止以后改形状/母版继承时把正文改丢。
 */
class PptTextTest {

    private val dir = System.getenv("MYAI_CFB_SAMPLES")?.takeIf { it.isNotBlank() }
        ?: "E:/AndroidProject/myai/.scratch/samples"

    private fun samples(): List<File> {
        val d = File(dir)
        assumeTrue("没有样本目录 $dir，跳过", d.isDirectory)
        val files = d.listFiles { f -> f.name.endsWith(".ppt") }?.sortedBy { it.name } ?: emptyList()
        assumeTrue("样本目录里没有 .ppt，跳过", files.isNotEmpty())
        return files
    }

    private fun open(f: File): Pair<CompoundFile, PptBinary> {
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf)
        assertTrue("${f.name} 没有 PowerPoint Document 流", ppt != null)
        return cf to ppt!!
    }

    private fun codepageOf(cf: CompoundFile): Int =
        PropSet.read(cf, "\u0005SummaryInformation")?.codepage ?: 0

    /** 具体到页的具体句子：段序读错、代码页拿错都会当场失败。 */
    @Test
    fun knownSentencesLandOnKnownPages() {
        val expect = mapOf(
            "2cade576206d5bf9a89479446973deeda5a9b549.ppt" to listOf(1 to "STNTUPLE", 1 to "Framework"),
            "37625.ppt" to listOf(1 to "A Maintenance Program for a bus fleet"),
            "41071.ppt" to listOf(1 to "Fundera, planera och involvera."),
            "empty_textbox.ppt" to listOf(1 to "Simple PPT attachment", 2 to "First Slide"),
            "119877_all_type_background_save_by_AOO.ppt" to listOf(1 to "Table", 1 to "autofit"),
            "23884_defense_FINAL_OOimport_edit.ppt" to listOf(1 to "Control Segment", 2 to "LAAS")
        )
        val problems = ArrayList<String>()
        for ((name, wants) in expect) {
            val f = File(dir, name)
            assumeTrue("缺样本 $name", f.isFile)
            val (cf, ppt) = open(f)
            val pages = ppt.pages(codepageOf(cf))
            for ((no, want) in wants) {
                val page = pages.getOrNull(no - 1)
                    ?: run { problems.add("$name 没有第 $no 页（共 ${pages.size} 页）"); continue }
                val hay = page.title + "\n" + page.body + "\n" + page.notes
                if (!hay.contains(want)) problems.add("$name 第 $no 页找不到「$want」")
            }
        }
        assertEquals("逐页取词不对：\n" + problems.joinToString("\n"), 0, problems.size)
    }

    /** 代码页：这批样本是 1252（西欧）与 1255（丹麦），拿错表整篇乱码。 */
    @Test
    fun codepageComesOutOfSummaryInformation() {
        val want = mapOf(
            "2cade576206d5bf9a89479446973deeda5a9b549.ppt" to 1252,
            "empty_textbox.ppt" to 1255,
            "41071.ppt" to 1252
        )
        for ((name, cp) in want) {
            val f = File(dir, name)
            assumeTrue("缺样本 $name", f.isFile)
            val (cf, _) = open(f)
            assertEquals("$name 代码页", cp, codepageOf(cf))
        }
    }

    /**
     * 不丢字：每一页真正用到的容器（`Slide` 与它的 `Notes`）里嵌的文本原子，
     * 逐行都必须能在这一页的标题/正文/备注里找到。
     *
     * 口径严格跟着页走：增量存盘留下的死副本、以及 PersistPtr 里活着却没被幻灯片文本表列出的孤儿容器
     * （37625.ppt 就有 1 个，里面只剩「Click to edit Master …」这种占位提示语）都不该出页，
     * 读出来反而是错的。
     */
    @Test
    fun pageContainersLoseNoText() {
        val problems = ArrayList<String>()
        var checked = 0
        for (f in samples()) {
            val (cf, ppt) = open(f)
            val cp = codepageOf(cf)
            for (p in ppt.pages(cp)) {
                val hay = p.title + "\n" + p.body + "\n" + p.notes
                for (box in listOfNotNull(p.container, p.notesBox)) {
                    for (a in box.findAll(PptBinary.TEXT_CHARS_ATOM) + box.findAll(PptBinary.TEXT_BYTES_ATOM)) {
                        val lines = ppt.textOf(a, cp).split('\n').map { it.trim() }
                            .filter { it.isNotEmpty() && it != "[对象]" && it.length > 3 }
                        if (lines.isEmpty()) continue
                        checked++
                        val miss = lines.firstOrNull { !hay.contains(it) }
                        if (miss != null)
                            problems.add("${f.name} 第 ${p.no} 页 @${a.start} 丢了「${miss.take(40)}」")
                    }
                }
            }
        }
        assertTrue("参与校验的文本原子太少，测不出东西（$checked 条）", checked > 60)
        assertEquals("有正文丢了：\n" + problems.take(12).joinToString("\n"), 0, problems.size)
    }

    /** 排版控制符不许原样交出去：0x0D/0x0B/0x0C 翻成换行，0x01/0x02 翻成「[对象]」。 */
    @Test
    fun noRawControlCharsLeak() {
        val bad = charArrayOf('\u000D', '\u000B', '\u000C', '\u0001', '\u0002', '\u0000', '\u0005')
        var seen = 0
        for (f in samples()) {
            val (cf, ppt) = open(f)
            for (p in ppt.pages(codepageOf(cf))) {
                for (s in p.shapes) {
                    seen++
                    for (ch in s.text) {
                        assertTrue("${f.name} 第 ${p.no} 页含裸控制符 ${ch.code}", !bad.contains(ch))
                    }
                }
            }
        }
        assertTrue("形状太少，测不出东西（$seen 个）", seen > 40)
    }

    /** 页序取自幻灯片文本表（instance 0）：段数=页数，最新一次存盘的段序决定先后。 */
    @Test
    fun pageOrderFollowsSlideListWithText() {
        for (f in samples()) {
            val (cf, ppt) = open(f)
            val ids = ArrayList<Int>()
            var last = ArrayList<Int>()
            for (l in ppt.all(PptBinary.SLIDE_LIST_WITH_TEXT)) {
                if (l.instance != PptBinary.SLWT_SLIDES) continue
                val ep = ArrayList<Int>()
                for (c in l.children) if (c.type == PptBinary.SLIDE_PERSIST_ATOM) {
                    val sid = ppt.field(c, 12)
                    if (sid !in ep) ep.add(sid)
                    if (sid !in ids) ids.add(sid)
                }
                if (ep.isNotEmpty()) last = ep
            }
            val pages = ppt.pages(codepageOf(cf))
            assertEquals("${f.name} 页数与幻灯片文本表段数不符", ids.size, pages.size)
            if (last.size == pages.size && last.isNotEmpty())
                assertEquals("${f.name} 页序应按最后一次存盘的段序", last, pages.map { it.slideId })
        }
    }
    /** 附件链路要的入口：一次拿全的 deck，文字带页码分节、代码页不能是 0。 */
    @Test
    fun deckTextIsReadyForModels() {
        var files = 0
        var chars = 0
        val perFile = ArrayList<String>()
        for (f in samples()) {
            val (cf, _) = open(f)
            val d = PptBinary.deck(cf)
            assertTrue("${f.name} deck 读不出来", d != null)
            assertTrue("${f.name} 代码页没兜住", (d!!.codepage ?: 0) > 0)
            val t = d.text()
            assertTrue("${f.name} deck 文字是空的", t.isNotEmpty())
            assertTrue("${f.name} 文字里没有页码分节", t.contains("第 1 页"))
            val sum = d.slides.sumOf { it.asText().length }
            assertTrue("${f.name} deck 比逐页加起来还短", t.length >= sum)
            files++
            chars += t.length
            perFile.add("${f.name} ${d.slides.size} 页/${t.length} 字/码页 ${d.codepage}")
        }
        File("E:/AndroidProject/myai/.scratch/text-deck.txt")
            .writeText("deck $files 份共 $chars 字\n" + perFile.joinToString("\n") + "\n")
        assertTrue("几份都没读出来（$files）", files > 5)
        assertTrue("平均每份字太少（$chars/$files）", chars > files * 200)
    }

    /**
     * 形状自带的那份文字只是「本次存盘的当前版」，同页文本表里还有一批段没落进形状——
     * 实测 37625.ppt 29 页里 9 页共 135 段只在文本表（页 13 光靠形状只剩 16 个字）；
     * 反过来也有形状带新版、文本表留着旧版的页。文字通道必须两边并起来，一段都不许少。
     */
    @Test
    fun 文本表的段一段都不能少() {
        var blocks = 0
        for (f in samples()) {
            val (cf, ppt) = open(f)
            val cp = PptBinary.codepageOf(cf)
            for (pg in ppt.pages(cp)) {
                val have = (pg.title + "\n" + pg.body).replace(Regex("\\s+"), "")
                for (b in pg.textBlocks) {
                    val t = ppt.textOf(b.text, cp).replace(Regex("\\s+"), "")
                    if (t.isEmpty()) continue
                    blocks++
                    assertTrue("${f.name} 第${pg.no}页漏了文本表里的「${t.take(40)}」", have.contains(t))
                }
                for (s in pg.shapes) {
                    val t = s.text.replace(Regex("\\s+"), "")
                    if (t.length < 2) continue
                    assertTrue("${f.name} 第${pg.no}页漏了形状里的「${t.take(40)}」", have.contains(t))
                }
            }
        }
        assertTrue("样本里一个文本表段都没读到（$blocks），肯定读错了", blocks > 100)
    }
}
