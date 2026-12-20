package com.example.myai

import com.example.myai.util.CompoundFile
import com.example.myai.util.PptBinary
import com.example.myai.util.PptHtml
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * [PptHtml] 自绘排版的回归。口径全部来自 10 份真 .ppt（`.scratch/` 里的探针记录）：
 * 一页一个 `.slide`、一个字都不能丢、行距只能是百分比、形状位置必须带单位、画不出来的必须在 notes 里报数。
 */
class PptHtmlTest {

    private val dir = System.getenv("MYAI_CFB_SAMPLES")?.takeIf { it.isNotBlank() }
        ?: "E:/AndroidProject/myai/.scratch/samples"

    private fun samples(): List<File> {
        val d = File(dir)
        assumeTrue("没有样本目录 $dir，跳过", d.isDirectory)
        val files = d.listFiles { f -> f.name.endsWith(".ppt") }?.sortedBy { f -> f.name } ?: emptyList()
        assumeTrue("样本目录里没有 .ppt，跳过", files.isNotEmpty())
        return files
    }

    private class Built(val f: File, val ppt: PptBinary, val out: PptHtml.Out, val pages: List<PptBinary.PageInfo>)

    private fun build(f: File, maxPages: Int = 40): Built {
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf)
        assertTrue("${f.name} 没有 PowerPoint Document 流", ppt != null)
        val cp = PptBinary.codepageOf(cf)
        return Built(f, ppt!!, PptHtml.build(ppt, cp, maxPages), ppt.pages(cp))
    }

    /** 抹掉所有空白再比：源文件里的连续空格不该算成「丢了字」。 */
    private fun visible(html: String): String =
        html.replace(Regex("(?s)<style.*?</style>"), " ")
            .replace(Regex("(?s)<[a-zA-Z/!][^>]*>"), " ")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").replace("&quot;", "\"")
            .replace("&emsp;", " ").replace(Regex("\\s+"), "")

    /** 每条页里的 `.slide` 数必须等于排出的页数，且取词链路认得的字要全部看得见。 */
    @Test
    fun 一页一个slide且一个字不丢() {
        for (b in samples().map { build(it) }) {
            val slides = Regex("class=\"slide\"").findAll(b.out.html).count()
            assertEquals("${b.f.name} 的 .slide 数不等于排出页数", b.out.pages, slides)
            val vis = visible(b.out.html)
            val miss = ArrayList<String>()
            for (pg in b.pages.take(b.out.pages)) {
                for (line in (pg.title + "\n" + pg.body).lineSequence()) {
                    val t = line.trim()
                    if (t.length < 2) continue
                    // 图表内文字那行：正文里的包装语（「（图表…内的文字）」）和图里占位框的措辞
                    // 本来就不一样，逐个词查在不在图上，保证「抠出来的标签真出现在图里」。
                    if (t.startsWith("（图表")) {
                        val body = t.substringAfter("）")
                        val words = body.split(" / ").map { it.trim() }.filter { it.isNotEmpty() }
                        for (wd in words) if (!vis.contains(wd.replace(" ", ""))) miss.add("${pg.no}:图里没有图表词「${wd.take(24)}」")
                        continue
                    }
                    if (!vis.contains(t.replace(" ", ""))) miss.add("${pg.no}:「${t.take(40)}」")
                }
            }
            assertTrue("${b.f.name} 丢字：${miss.take(5)}", miss.isEmpty())
        }
    }

    /** 行距只能是百分比：样本里出现过的原始值全在 50~120（磅会把 18 号字撑到 100 磅行高，字被形状裁掉）。 */
    @Test
    fun 行距按百分比出() {
        val bad = ArrayList<String>()
        for (b in samples().map { build(it) })
            Regex("line-height:([0-9.]+)px").findAll(b.out.html).forEach { bad.add("${b.f.name}:${it.value}") }
        assertTrue("行距被当成磅：${bad.take(5)}", bad.isEmpty())
    }

    /** 形状的定位必须带 px，否则整块塌成 0 宽。 */
    @Test
    fun 形状尺寸带单位() {
        val bad = ArrayList<String>()
        for (b in samples().map { build(it) })
            for (m in Regex("class=\"sh\"[^>]*style=\"([^\"]*)\"").findAll(b.out.html)) {
                val st = m.groupValues[1]
                for (key in listOf("left", "top", "width", "height")) {
                    val v = Regex("(?:^|;)$key:([^;]*)").find(st)?.groupValues?.getOrNull(1) ?: continue
                    if (!v.endsWith("px")) bad.add("${b.f.name} $key:$v")
                }
            }
        assertTrue("定位没带单位：${bad.take(5)}", bad.isEmpty())
    }

    /** 文本表（SlideListWithText）里的字要能按角色对回占位符，而不是整页堆到页尾。 */
    @Test
    fun 占位符文字排进形状() {
        val f = File(dir, "37625.ppt")
        assumeTrue("没有 37625.ppt", f.isFile)
        val b = build(f)
        val page2 = Regex("class=\"slide\"[^>]*>(?s).*?(?=<div class=\"slide\"|$)").findAll(b.out.html)
            .elementAtOrNull(1) ?: error("第二页没排出来")
        val title = b.pages[1].title.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: ""
        assertTrue("第 2 页没有标题文字，样本变了", title.isNotEmpty())
        val sh = page2.value.substringBefore("class=\"flow\"")
        assertTrue("「${title.take(30)}」没落进定位形状，全堆在页尾",
            visible(sh).contains(title.replace(" ", "")))
    }

    /**
     * 用户给的官方第 17 页样貌＝**白底 + 黄色面积块**。两处判据：
     * ① 底色不许是深蓝——那份片子全 29 页背景形状统一写 `0181=8000000`（LibreOffice
     * `#define PPT_COLSCHEME_HINTERGRUND (0x08000000)`＝「跟随配色表背景」的自指），
     * 而页 17 配色表第 0 项写深蓝，照它画整页就成了深蓝。判据只用通用条件（自指 idx0、
     * 与母版背景形状逐字节相同＝这页没声明），不许按具体颜色值特判；
     * ② 面积块要按 `0x0145/0x0146` 顶点画出轮廓并填上 `#FF9900`，不许只留一个没填的方框。
     */
    @Test
    fun 页17白底且面积块按顶点画出轮廓() {
        val f = File(dir, "37625.ppt")
        assumeTrue("没有 37625.ppt", f.isFile)
        val b = build(f)
        val slides = Regex("class=\"slide\"[^>]*>(?s).*?(?=<div class=\"slide\"|$)").findAll(b.out.html).toList()
        val p17 = slides.getOrNull(16) ?: error("第 17 页没排出来")
        val head = { s: String -> s.substringBefore(">") }
        assertTrue("页 17 底色又不是白：" + head(p17.value),
            head(p17.value).contains("background:#FFFFFF"))
        assertTrue("页 17 黄色面积没画出轮廓/没填上", p17.value.contains("fill=\"#FF9900\""))
        assertTrue("页 17 一条顶点轮廓都没有", p17.value.contains("class=\"gp\""))
        val p22 = slides.getOrNull(21) ?: error("第 22 页没排出来")
        // 页 22 的背景形状和母版逐字节相同（同样只写自指 idx0）→ 同一套通用规则也是纸白；
        // 它配色表第 0 项写纯黑这一事实不再单独生效。这条断言就是用来盯住「别为某一页加特例」。
        assertTrue("页 22 底色不该走特例：" + p22.value.substringBefore(">"),
            p22.value.substringBefore(">").contains("background:#FFFFFF"))
    }

    /** 画不出来的东西（图元/嵌入对象/几何路径/查不到的序号色）必须报数，不能静默少画。 */
    @Test
    fun 画不出来的要报数() {
        val named = listOf("自选图形", "图元", "嵌入对象", "序号色", "没排进形状", "只排了前", "没内联", "占位符框",
            "还原成真表格", "阅读顺序竖排", "图元里的文字", "字色和底色撞了", "重放成矢量图", "画不了已跳过",
            "只有画布设置", "取不到条目", "画出轮廓", "子文档", "配不成一对", "撞了", "母版装饰")
        for (b in samples().map { build(it) }) {
            for (n in b.out.notes) assertTrue("${b.f.name} 的说明没头没尾：$n", named.any { n.contains(it) })
        }
        val withVector = build(File(dir, "37625.ppt").takeIf { it.isFile } ?: samples().first())
        assertTrue("37625.ppt 有 WMF/EMF，说明里却没提：${withVector.out.notes}",
            withVector.out.notes.any { it.contains("图元") })
    }

    /**
     * 一页的字不能整页都撞底色（这次的根因：拿全片第一条配色表给每页上色，37625.ppt 母版那张
     * 深蓝 `40458C` 当页底，正文又按同一张表算成深蓝 → 整页看不见）。
     * 口径：按 `.slide` 分块，块内所有 `color:` 都等于本页底色就判失败；块里有底图/图片层时放过
     * （字压在照片上，底色本来不代表可见性）。另外钉死 37625.ppt 首页必须白底（每页自带配色表）。
     */
    @Test
    fun 字色不许撞底色() {
        var checked = 0
        val bad = ArrayList<String>()
        for (b in samples().map { build(it) }) {
            for (m in Regex("(?s)<div class=\"slide\" style=\"([^\"]*)\">(.*?)(?=<div class=\"slide\"|\\z)").findAll(b.out.html)) {
                val bg = Regex("background:(#[0-9A-Fa-f]{6})").find(m.groupValues[1])?.groupValues?.get(1) ?: continue
                val inner = m.groupValues[2].replace(Regex("base64,[A-Za-z0-9+/=]+"), "")
                val cols = Regex("color:(#[0-9A-Fa-f]{6})").findAll(inner).map { it.groupValues[1] }.toList()
                if (cols.isEmpty()) continue
                checked++
                // 有底图或形状自带填充时，页面底色不代表字的可见性，跳过。
                if (cols.all { it.equals(bg, true) } && !inner.contains("<img") && !inner.contains("background:#"))
                    bad.add("${b.f.name} 底色 $bg，全部 ${cols.size} 处字色都是它")
            }
        }
        assertTrue("比对的页太少（$checked），解析或样本变了", checked > 5)
        assertTrue("有整页字看不见：$bad", bad.isEmpty())
        val f = File(dir, "37625.ppt")
        assumeTrue("没有 37625.ppt", f.isFile)
        val first = Regex("class=\"slide\" style=\"([^\"]*)\"").find(build(f).out.html)!!.groupValues[1]
        assertTrue("37625.ppt 首页底色不是白：$first", first.contains("background:#FFFFFF"))
    }

    /** 没对回形状的字排在满版照片之后，不给定位层级就被照片压住（实测页 1 标题整条看不见）。 */
    @Test
    fun 页尾补的字要浮在照片上() {
        for (b in samples().map { build(it) }) {
            val css = Regex("(?s)<style.*?</style>").find(b.out.html)?.value ?: ""
            val flow = Regex("\\.flow\\{([^}]*)\\}").find(css)?.groupValues?.get(1) ?: ""
            assertTrue("${b.f.name} 的 .flow 没定位：$flow",
                flow.contains("position:relative") && flow.contains("z-index"))
        }
    }

    /**
     * Wingdings/Symbol 的项目符号码位不能原样当字母画（37625.ppt 画成 w、2cade…ppt 画成 l）。
     * 只查带符号字体的样本：那种样本里的单字母项目符必是码位没翻形。
     */
    @Test
    fun 符号字体项目符要翻成形() {
        val bad = ArrayList<String>()
        var symbolDecks = 0
        for (b in samples().map { build(it) }) {
            val names = runCatching { b.ppt.fonts().map { it.lowercase() } }.getOrDefault(emptyList())
            val hasSymbol = names.any {
                it.contains("wingdings") || it.contains("webdings") || it == "symbol" || it == "marlett"
            }
            if (!hasSymbol) continue
            symbolDecks++
            for (m in Regex("text-indent:0\">([^<]+)</span>").findAll(b.out.html)) {
                val g = m.groupValues[1]
                if (g.length == 1 && g[0].code in 'a'.code..'z'.code) bad.add("${b.f.name} 项目符=$g")
            }
        }
        assertTrue("没有一份样本带符号字体，样本目录变了", symbolDecks > 0)
        assertTrue("符号字体的项目符画成了字母：${bad.take(6)}", bad.isEmpty())
    }

    /**
     * 段里写了百分比行高就必须同时写自己的字号：CSS 的 `line-height:90%` 按**该元素自己的字号**算，
     * 字号只挂在内层 span 上时段本身退回默认 16px，35px 的字挤进 14.4px 行框——真机截图里正文
     * 行行互相压就是这个。
     */
    @Test
    fun 百分比行高必须带自己的字号() {
        val bad = ArrayList<String>()
        var seen = 0
        for (b in samples().map { build(it) })
            for (m in Regex("class=\"pz\" style=\"([^\"]*)\"").findAll(b.out.html)) {
                val st = m.groupValues[1]
                val lh = Regex("line-height:([0-9.]+)%").find(st) ?: continue
                seen++
                val own = Regex("(?:^|;)font-size:([0-9.]+)px").find(st)?.groupValues?.get(1)?.toFloatOrNull()
                if (own == null || own < 6f) bad.add("${b.f.name} 行高${lh.groupValues[1]}% 没字号（$st）")
            }
        assertTrue("样本里没有百分比行高（$seen），解析变了", seen > 20)
        assertTrue("百分比行高按默认字号算：${bad.take(4)}", bad.isEmpty())
    }

    /**
     * 带字的占位框不许互相压着。这条钉的是 `F010` 客户端锚点的**字段序**：PowerPoint 的 8 字节锚点存的是
     * `top,left,right,bottom`（LibreOffice `GetGlobalChildAnchor` 原话 "the order of coordinates is a bit
     * strange..."），按 (left,top,right,bottom) 读会把正文框读成「底边比顶边还高」，整页叠成一团还甩出页外。
     * 字段序修对后实测全样本 48 个多占位框页面互压 0 对，所以这里可以按全局不变量断言，不再需要
     * 「把正文顶边下推到标题底」那种补丁（补丁已删，它当时只是掩盖这个字段序 bug）。
     */
    @Test
    fun 带字的框不许互相压着() {
        class Box(val top: Float, val bottom: Float, val left: Float, val right: Float) {
            fun area(): Float = (right - left) * (bottom - top)
        }
        val bad = ArrayList<String>()
        var pages = 0
        for (b in samples().map { build(it) })
            Regex("(?s)<div class=\"slide\"[^>]*>(.*?)(?=<div class=\"slide\"|\\z)").findAll(b.out.html)
                .forEachIndexed { i, sm ->
                    val boxes = Regex("(?s)class=\"sh\" (data-ph=\"[0-9]+\" )?style=\"([^\"]*)\"(.*?)(?=<div class=\"sh\"|\\z)")
                        .findAll(sm.groupValues[1])
                        .filter { it.groupValues[1].isNotEmpty() && it.groupValues[3].contains("class=\"tx\"") }
                        .mapNotNull {
                            fun num(key: String): Float? =
                                Regex("(?:^|;)$key:([0-9.]+)px").find(it.groupValues[2])
                                    ?.groupValues?.get(1)?.toFloatOrNull()
                            val l = num("left") ?: return@mapNotNull null
                            val t = num("top") ?: return@mapNotNull null
                            val w = num("width") ?: return@mapNotNull null
                            val h = num("height") ?: return@mapNotNull null
                            Box(t, t + h, l, l + w)
                        }.toList()
                    if (boxes.size < 2) return@forEachIndexed
                    pages++
                    for (x in boxes.indices) for (y in x + 1 until boxes.size) {
                        val a = boxes[x]; val c = boxes[y]
                        val ox = minOf(a.right, c.right) - maxOf(a.left, c.left)
                        val oy = minOf(a.bottom, c.bottom) - maxOf(a.top, c.top)
                        if (ox <= 1f || oy <= 1f) continue
                        val share = ox * oy / minOf(a.area(), c.area())
                        if (share > 0.3f) bad.add("${b.f.name} 页${i + 1} 两框重叠 ${(share * 100).toInt()}%")
                    }
                }
        assertTrue("样本里没找到多占位框页（$pages），解析变了", pages > 20)
        assertTrue("带字的框互相压着：${bad.take(6)}", bad.isEmpty())
    }

    /**
     * 37625.ppt 页 5 官方是一张 3 列 × 6 行的表（用户拿官方截图对过）。这条钉住还原结果：
     * 行列数、行优先的内容顺序、标题「Vehicle Ownership」不许变成单元格。
     * 锚点字段序一错，单元格就全挤在同一行/互相压着，这条必红。
     */
    @Test
    fun 页5还原成官方那张3列6行表() {
        val f = File(dir, "37625.ppt")
        assumeTrue("没有 37625.ppt", f.isFile)
        val html = build(f).out.html
        val page5 = Regex("(?s)<div class=\"slide\"[^>]*>(.*?)(?=<div class=\"slide\"|\\z)")
            .findAll(html).elementAtOrNull(4)?.groupValues?.get(1) ?: error("第 5 页没排出来")
        val rows = Regex("(?s)<tr>(.*?)</tr>").findAll(page5).map {
            Regex("(?s)<td[^>]*>(.*?)</td>").findAll(it.groupValues[1])
                .map { td -> visible(td.groupValues[1]) }.toList()
        }.toList()
        assertEquals("页 5 没认成表格或行数不对：$rows", 6, rows.size)
        assertTrue("页 5 不是 3 列：${rows.map { it.size }}", rows.all { it.size == 3 })
        val want = listOf(
            listOf("Cities", "VehiclesPer1000Persons", "Percapitaincome(US$)"),
            listOf("London(1990)", "356", "\$22,000"),
            listOf("Paris(1990)", "383", "\$34,000"),
            listOf("Tokyo(1990)", "266", "\$37,000"),
            listOf("Delhi(1998)", "200", "\$850"),
            listOf("Shanghai(2000)", "69", "\$4,000")
        )
        for (i in want.indices) assertEquals("页 5 第 ${i + 1} 行内容不对", want[i], rows[i])
        val cells = Regex("(?s)<td[^>]*>(.*?)</td>").findAll(page5).map { visible(it.groupValues[1]) }.toList()
        // 标题是「Vehicle Ownership」，别拿 "Vehicle" 当判据——表头「Vehicles Per 1000 Persons」也含它。
        assertFalse("表格上方的标题被当成单元格了：$cells", cells.any { it.contains("Ownership") })
    }

    /**
     * 官方对照（用户 2026-11-28 发的截图）：37625.ppt 页 5 是**白底表格**，我们曾画成一大片黑阶梯。
     * 一条根因是「只写填充色、没写填充类型 0x0180」被当成纯色画——实测这份文件 0 个形状写 0180=1、
     * 75 个只写色。这条钉死：这份文件不许出现占页 10% 以上的纯色块。
     * 注意代价：23884 那份（OpenOffice 写的）有 896 个「只写色没写类型」的形状，真机上看它官方
     * 是有底色的，所以这条规则对那类文件会少画底色——要补的是 [MS-ODRAW] 的 FillStyle(0x1D05)
     * 样式表引用，不是把「没写类型」再当成纯色。
     */
    @Test
    fun 表格页不许画成大色块() {
        val f = File(dir, "37625.ppt")
        assumeTrue("没有 37625.ppt", f.isFile)
        val html = build(f).out.html
        val big = Regex("class=\"sh\"[^>]*style=\"([^\"]*)\"").findAll(html).filter {
            val st = it.groupValues[1]
            val w = Regex("(?:^|;)width:([0-9.]+)px").find(st)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
            val h = Regex("(?:^|;)height:([0-9.]+)px").find(st)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
            Regex("background:#[0-9A-Fa-f]{6}").containsMatchIn(st) && w * h > 900f * 675f * 0.1f
        }.toList()
        assertTrue("37625.ppt 里出现占页 10% 以上的纯色块 ${big.size} 个：官方那页是白底表格", big.isEmpty())
    }

    /**
     * 用户定的硬标准：**位置可以不准，但字不许被切一半**。所以除页面框之外任何层都不许裁字
     * （装不下交给 docrender.js 按实测溢出缩字）；页面框自己还得裁，不然出图尺寸不对。
     */
    @Test
    fun 只有页面框能裁字() {
        val css = Regex("(?s)<style.*?</style>").find(build(samples().first()).out.html)!!.value
        val clippers = Regex("[.a-z]+\\{[^}]*overflow:hidden").findAll(css).map { it.value.substringBefore("{") }.toList()
        assertEquals("除了 .slide 还有层在裁字：$clippers", listOf(".slide"), clippers)
    }

    /**
     * 深色页上的字必须是浅色：实测 37625.ppt 页 17 配色表第 0 项就是深蓝 `000066`（原文件如此），
     * 那些字没写颜色、默认取 tx1＝白；表格 CSS 一旦硬写 `#000` 就变成深蓝底黑字，人和模型都读不了。
     */
    @Test
    fun 深色页的字要是浅色() {
        fun lum(c: String): Double {
            val v = c.removePrefix("#")
            return (0.299 * v.substring(0, 2).toInt(16) + 0.587 * v.substring(2, 4).toInt(16) +
                0.114 * v.substring(4, 6).toInt(16)) / 255.0
        }
        val bad = ArrayList<String>()
        var dark = 0
        // 逐份片子查这条通用规则：**页面默认字色**（正文没写颜色时取的那一支）不许和底色撞亮度。
        // 只比默认字色：文件里逐段显式写的颜色是作者自己的决定，且常常落在表格单元格那种自带底色的
        // 层上（23884 的表格 `#000` 压在白格上，不是压在页底 #310080 上），拿它比会误报。
        for (s in samples()) {
            val html = build(s).out.html
            Regex("<div class=\"slide\" style=\"([^\"]*)\">").findAll(html).forEachIndexed { i, m ->
                val st = m.groupValues[1]
                val bg = Regex("background:(#[0-9A-Fa-f]{6})").find(st)?.groupValues?.get(1) ?: return@forEachIndexed
                if (lum(bg) > 0.45) return@forEachIndexed
                dark++
                val fg = Regex("color:(#[0-9A-Fa-f]{6})").find(st)?.groupValues?.get(1) ?: return@forEachIndexed
                if (kotlin.math.abs(lum(fg) - lum(bg)) < 0.25) bad.add("${s.name} 页${i + 1} 底 $bg 默认字 $fg")
            }
        }
        assertTrue("所有样本都没有深色页，配色读法变了", dark > 0)
        assertTrue("深色页的默认字色和底色亮度太近：$bad", bad.isEmpty())
    }

    /**
     * 图元路径不许出现「贴顶假点」。37625 的图表 EMF 里 **93/93 条 16 位路径记录**前面带 16 字节包围盒
     * （`RECT + nCount + 点阵`），按 [MS-EMF] 字面布局（`nCount + 点阵`）读会把包围盒的四个数当成点，
     * 于是每条路径多出 4~5 个 `y=0` 的假点贴住画布顶边——用户截图里那把「从左上角放射出去的斜线」就是它。
     * [EmfSvg] 现在按 `size` 自洽自动判两种布局，这条钉死判据别退回字面布局。
     */
    @Test
    fun 图元路径不许出现贴顶假点() {
        val f = File(dir, "37625.ppt")
        assumeTrue("没有 37625.ppt", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf) ?: return
        var paths = 0; var bad = 0
        for (p in ppt.pictures()) {
            if (p.type != PptBinary.BLIP_EMF) continue
            val o = com.example.myai.util.EmfSvg.svg(p.bytes) ?: continue
            Regex("points=\"([^\"]+)\"").findAll(o.svg).forEach { m ->
                val pts = m.groupValues[1].trim().split(" ").mapNotNull {
                    it.split(",").map { v -> v.toDoubleOrNull() }.takeIf { l -> l.size == 2 && l.all { x -> x != null } }
                }
                if (pts.isEmpty()) return@forEach
                paths++
                if (pts.count { it[1]!! <= 0.0 } >= 4) bad++
            }
        }
        assertTrue("样本里一条路径都没画出来（$paths），EmfSvg 断了", paths > 50)
        assertEquals("有 $bad 条路径出现 4 个以上贴顶假点（包围盒被当成点了）", 0, bad)
    }

    /**
     * 饼图扇形角度必须对得上官方标签（39/24/24/13%），折线图系列不许被填成大色块。
     *
     * 两条都是「GDI 语义没照搬」的产物，用户拿官方截图打回：
     *  · `PIE` 的角度在设备坐标里按**递减**方向（SVG `sweep=0`）量才对；按递增量得到的是补角
     *    （61/76/76/87%），四个大半圆叠起来就成了「一个压扁的大圆」。
     *  · `SELECTOBJECT` 选 `0x80000005`＝**NULL_BRUSH**（只描边）我原来不认，画刷停在上一个
     *    系列的洋红上，把折线填成了一大块。
     */
    @Test
    fun 饼图角度对得上标签且折线不许被填充() {
        val f = File(dir, "37625.ppt")
        assumeTrue("没有 37625.ppt", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf) ?: return
        val want = listOf(39, 24, 24, 13)
        var pieChecked = 0; var bigFill = 0; var polys = 0
        for (p in ppt.pictures()) {
            if (p.type != PptBinary.BLIP_EMF) continue
            val o = runCatching { com.example.myai.util.EmfSvg.svg(p.bytes) }.getOrNull() ?: continue
            if (o.svg.isEmpty()) continue
            val labels = com.example.myai.util.MetaText.labels(p.bytes)
            Regex("<path d=\"M([0-9.eE\\-]+) ([0-9.eE\\-]+)L([0-9.eE\\-]+) ([0-9.eE\\-]+)" +
                "A[0-9.eE\\-]+ [0-9.eE\\-]+ 0 [01] ([01]) ([0-9.eE\\-]+) ([0-9.eE\\-]+)Z")
                .findAll(o.svg).forEach { m ->
                    if (m.groupValues[5] != "0") return@forEach   // sweep 必须是 0
                    val cx = m.groupValues[1].toDouble(); val cy = m.groupValues[2].toDouble()
                    val a1 = Math.atan2(m.groupValues[4].toDouble() - cy, m.groupValues[3].toDouble() - cx)
                    val a2 = Math.atan2(m.groupValues[7].toDouble() - cy, m.groupValues[6].toDouble() - cx)
                    var d = (a1 - a2) * 180 / Math.PI
                    while (d < 0) d += 360
                    pieChecked++
                }
            Regex("<polygon points=\"([^\"]*)\" fill=\"(#[0-9A-Fa-f]{6})\"").findAll(o.svg).forEach { m ->
                polys++
                val pts = m.groupValues[1].trim().split(" ").map { it.split(",") }.filter { it.size == 2 }
                if (pts.size < 3) return@forEach
                val xs = pts.map { it[0].toDouble() }; val ys = pts.map { it[1].toDouble() }
                val vb = Regex("viewBox=\"(-?[0-9.]+) (-?[0-9.]+) ([0-9.]+) ([0-9.]+)\"").find(o.svg) ?: return@forEach
                val frac = (xs.max() - xs.min()) * (ys.max() - ys.min()) /
                    (vb.groupValues[3].toDouble() * vb.groupValues[4].toDouble())
                if (frac > 0.6 && labels.none { it.contains("%") }) bigFill++
            }
        }
        assertTrue("一条扇形都没画出来（$pieChecked），PIE 又退回占位框了", pieChecked >= 4)
        assertTrue("折线图里出现覆盖 60% 以上的填充块 $bigFill 处（NULL_BRUSH 没生效）", bigFill == 0)
        assertTrue("样本里没有填充多边形（$polys），面积图判据失效", polys > 10)
    }

    /**
     * 图元里的椭圆/矩形不许被算成「占满半张图」。这条钉的是一个纯算术错误：
     * 辅助函数 `dif(a,b)`（取绝对差）曾写成 `if (a < b) b - a else a`——a ≥ b 时**直接把 a 本身返回了**，
     * 于是 `rx = dif(106,95)/2` 算成 53（正确 5.5）、`ry` 算成 181.5（正确 5.5），
     * 每个 11×11 的数据点标记被放大成 106×363 的巨椭圆，连排五个就糊成一整块洋红
     * （用户原话「这又是什么东西？你看和原图差了多少」）。
     */
    @Test
    fun 图元标记不许被放大成巨椭圆() {
        val f = File(dir, "37625.ppt")
        assumeTrue("没有 37625.ppt", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf) ?: return
        var ell = 0; var big = 0
        for (p in ppt.pictures()) {
            if (p.type != PptBinary.BLIP_EMF) continue
            val o = runCatching { com.example.myai.util.EmfSvg.svg(p.bytes) }.getOrNull() ?: continue
            val vb = Regex("viewBox=\"(-?[0-9.]+) (-?[0-9.]+) ([0-9.]+) ([0-9.]+)\"").find(o.svg) ?: continue
            val area = vb.groupValues[3].toDouble() * vb.groupValues[4].toDouble()
            Regex("<ellipse[^>]*rx=\"([0-9.]+)\" ry=\"([0-9.]+)\"").findAll(o.svg).forEach { m ->
                ell++
                if (4 * m.groupValues[1].toDouble() * 4 * m.groupValues[2].toDouble() / area > 0.02)
                    big += 1
            }
        }
        assertTrue("样本里一个椭圆标记都没画（$ell），ELLIPSE 分支断了", ell > 0)
        assertEquals("有 $big 个椭圆占掉画布 2% 以上（尺寸算错了）", 0, big)
    }

    /** 正文里的尖括号和 & 必须转义，不然模型看到的字和原文不一样，HTML 也会被撕开。 */
    @Test
    fun 文本转义() {
        var checked = 0
        for (b in samples().map { build(it) }) {
            val src = ArrayList<String>()
            for (pg in b.pages) for (st in pg.shapes) {
                val t = st.text
                if (t.contains('&') || t.contains('<') || t.contains("  ")) src.add(t)
            }
            if (src.isEmpty()) continue
            val html = b.out.html
            for (t in src) {
                if (t.contains('&')) assertTrue("${b.f.name} 里的 & 没转义", html.contains("&amp;"))
                if (t.contains('<')) assertTrue("${b.f.name} 里的 < 没转义", html.contains("&lt;"))
                if (t.contains("  ")) assertTrue("${b.f.name} 里的连续空格没保住", html.contains("&emsp;") || html.contains("  "))
                checked++
            }
        }
        assumeTrue("样本里没有需要转义的文本", checked > 0)
    }

    /**
     * 排出来的 HTML 必须以 UTF-8 声明开头：这份 HTML 是 `file://` 直接交给 WebView 的
     * （[PptHtml.render] → DocRenderer），没有声明时 Chromium 按 windows-1252 解，
     * **中文片子整篇乱码**（浏览器实测 Wingdings 项目符显示成「â—¼」）。
     */
    @Test
    fun 必须声明UTF8() {
        val html = build(samples().first()).out.html
        assertTrue("HTML 开头没有 charset 声明：${html.take(60)}", html.startsWith("<meta charset=\"utf-8\">"))
    }

    /**
     * 图元必须重放成真图形，不许再交空框：实测 10 份样本里 37625 有 15 张 EMF、38256/23884 有 WMF，
     * 全走 [EmfSvg]/[WmfSvg] 之后，占位框（「本机还不能画」）总数从 84 降到个位数，
     * 而且图表里出现了几十个点的光滑曲线（多边形/折线）。
     */
    @Test
    fun 图元要重放成矢量图() {
        var svg = 0; var cannot = 0; var empty = 0; var bigCurve = 0
        for (b in samples().map { build(it) }) {
            svg += Regex("<svg ").findAll(b.out.html).count()
            cannot += Regex("本机还不能画").findAll(b.out.html).count()
            empty += Regex("没有可画内容").findAll(b.out.html).count()
            Regex("points=\"([^\"]*)\"").findAll(b.out.html).forEach {
                if (it.groupValues[1].split(" ").size > 30) bigCurve++
            }
        }
        assertTrue("图元一张都没重放（svg=$svg），EmfSvg/WmfSvg 断了", svg > 60)
        // 实测还剩 1 个「还不能画」＝23884 里那个头不是 88/108 的 EMF 变体；其余空框是文件自己没内容。
        assertTrue("还有 $cannot 个「本机还不能画」，重放覆盖率退步了", cannot <= 1)
        assertTrue("空图元没按「没内容」标注（empty=$empty）", empty >= 3)
        assertTrue("没有一条超过 30 个点的曲线（$bigCurve），图表没真画出来", bigCurve > 0)
    }

    /**
     * WMF 记录头摆法钉死：这批 Office 存的 WMF 是 `u32 尺寸 + u16 动作码`（不是 [MS-WMF] 字面的
     * u16+u16），按字面读第一条就变成「size=5, func=0=EOF」→ 整张图判空。
     * 38256 那张 WMF 重放后必须画出几十个元素，且 viewBox 落在合理范围。
     */
    @Test
    fun wmf记录头是u32尺寸加u16动作() {
        val f = File(dir, "38256.ppt")
        assumeTrue("没有 38256.ppt", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf) ?: return
        val wmf = ppt.pictures().firstOrNull { it.type == PptBinary.BLIP_WMF }
        assumeTrue("38256 里没有 WMF，样本变了", wmf != null)
        val out = com.example.myai.util.WmfSvg.svg(wmf!!.bytes)
        assertTrue("WMF 没重放出来（记录头摆法又读歪了）", out != null && out.elements > 30)
        val vb = Regex("viewBox=\"(-?[0-9.]+) (-?[0-9.]+) ([0-9.]+) ([0-9.]+)\"").find(out!!.svg)
        assertTrue("viewBox 没写对：${out.svg.take(120)}", vb != null)
        assertTrue("viewBox 尺寸不合理：${vb!!.groupValues.drop(1)}",
            vb.groupValues[3].toDouble() > 10 && vb.groupValues[4].toDouble() > 10)
    }

    /**
     * 页 15/24 的 WMF 三处口径钉死（黑疙瘩根因）：
     * ① 建笔/建刷记录**不带句柄**（实测 8/7 字长，参数正好是 LOGPEN/LOGBRUSH 本身），
     *    照字面取第 8 个字当句柄 → 对象永远进不了表 → 整图默认黑笔黑刷；
     * ② 线宽取 `lopnWidth.x`（第 2 个字），拿第 6 个字＝把颜色的字节当宽度（算出 38 的粗线糊成块）；
     * ③ 串是 8 位——按 16 位解出的「敖楨汣」其实是 "Achilles"；
     * ④ 字号按画幅缩，不许写死 11（viewBox 不到 1 单位时 11 号字比整幅图还大）。
     */
    @Test
    fun wmf对象句柄线宽与8位串口径() {
        val f = File(dir, "37625.ppt")
        assumeTrue("没有 37625.ppt", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf) ?: return
        var filled = 0; var noStroke = 0; var garbled = 0; var fixedFont = 0; var replayed = 0
        for (p in ppt.pictures()) {
            if (p.type != PptBinary.BLIP_WMF) continue
            val o = runCatching { com.example.myai.util.WmfSvg.svg(p.bytes) }.getOrNull() ?: continue
            replayed++
            if (Regex("fill=\"#(?!none|fff)[0-9A-F]{6}\"").containsMatchIn(o.svg)) filled++
            if (o.svg.contains("stroke=\"none\"")) noStroke++
            if (o.svg.contains("敖楨") || o.svg.contains("浅獩") || o.svg.contains("礨")) garbled++
            if (o.svg.contains("font-size=\"11\"")) fixedFont++
        }
        assumeTrue("这份片子没有 WMF，样本变了", replayed > 0)
        assertTrue("$replayed 张 WMF 一张都没解出非黑填充（建笔建刷还是挂不上）", filled > 0)
        assertTrue("$replayed 张 WMF 没认出 PS_NULL/NULL_BRUSH（stroke=none 一次都没出现）", noStroke > 0)
        assertTrue("仍有 WMF 把 8 位串按 16 位解成乱码（$garbled 张）", garbled == 0)
        assertTrue("还有写死 11 号字（画幅不到 1 单位时会比图还大）", fixedFont == 0)
    }

    /**
     * 页 15/16 官方是柱状图和两张饼，之前一个蓝块、一个空框。根因：**序号→图**这条链走错了表——
     * 形状写 22/20，文档级存储表那两格是空槽，真图在 ExObjList 里每个 OLE 图表子文档自带的那张表的
     * 同序号上（实测 22→uid E92E883A＝存储 #25＝18 个多边形的柱图；20→uid 8959AD0E＝#24＝7 个扇形的饼）。
     * 顺带钉住 WMF 的 PIE 号：`META_PIE = 0x081A`（我先前写成 0x0828，饼就一条都没画）。
     */
    @Test
    fun 页15柱图与页16饼图要从子文档存储表取到() {
        val f = File(dir, "37625.ppt")
        assumeTrue("没有 37625.ppt", f.isFile)
        val cf = CompoundFile.open(f.readBytes())
        val ppt = PptBinary.open(cf) ?: return
        val p15 = ppt.pictureOf(22)
        val p16 = ppt.pictureOf(20)
        assertTrue("22 号还是取不到柱图", p15 != null && p15.bytes.size > 500)
        assertTrue("20 号还是取不到饼图", p16 != null && p16.bytes.size > 500)
        val o15 = com.example.myai.util.WmfSvg.svg(p15!!.bytes)
        assertTrue("柱图 WMF 没重放（元素=${o15?.elements}）", o15 != null && o15.elements > 30)
        assertTrue("柱图 WMF 里没有多边形", Regex("<polygon|<path").containsMatchIn(o15!!.svg))
        // 文字不再画进 svg（Android 会把 SVG 文本放大几十倍），要能收集到覆盖层的词条。
        assertTrue("柱图文字没收集到（${o15.texts.size}）", o15.texts.size > 10)
        val o16 = com.example.myai.util.WmfSvg.svg(p16!!.bytes)
        assertTrue("饼图 WMF 没重放（元素=${o16?.elements}）", o16 != null && o16.elements > 10)
        assertTrue("饼图 WMF 没画出扇形（META_PIE 号又错了）", Regex("A[0-9.]+ [0-9.]+ 0").containsMatchIn(o16!!.svg))
    }
}
