package com.example.myai.util

import android.content.Context
import android.net.Uri
import android.util.Base64
import java.io.File

/**
 * 老式 .ppt 的版面还原：把 [PptBinary] 解出来的形状几何 + 已叠母版的文字样式，
 * 写成「一页一个 `.slide` 容器、形状按绝对定位摆」的 HTML，再交给 [DocRenderer]
 * 用 html2canvas 逐页截成 JPEG。
 *
 * 为什么不合成 pptx 再走现成的 pptx-browser：那条路要先造出整个 OPC 包
 * （`[Content_Types].xml`、presentation、slideMaster、slideLayout、theme 一件都不能少），
 * 而那套排版库缺任一件就整页不画——等于把成图质量押在一个已经打过两次上游补丁的库上。
 * 自绘 HTML 直接用 .ppt 自己解出来的坐标和样式，链路更短，也顺手让 .doc（#98）复用同一套截屏管线。
 *
 * 单位口径（10 份真样本实测）：几何锚点是 1/8 磅，文本内缩进和线宽是 EMU（1pt = 12700），两者不能混用。
 */
object PptHtml {

    /** [DocRenderer] 认这个 kind：把 `/doc.bin` 当成已经排好的 HTML 读，而不是 docx/pptx 二进制。 */
    const val KIND = "slides"

    /** 一份 .ppt 的读入上限：再大就别提本机了，连记录树展开都吃紧。 */
    const val MAX_PPT_BYTES = 120L * 1024 * 1024

    /** 单张图和整页 HTML 的内联预算——base64 膨胀 4/3，HTML 串太长会把排版页自己撑崩。 */
    private const val MAX_IMAGE_BYTES = 3_000_000
    private const val MAX_INLINE_BYTES = 14_000_000

    /** Escher 没写文本内缩进时的缺省值（EMU）：左右 0.1 英寸、上下 0.05 英寸，PowerPoint 就这么缺省。 */
    private const val INS_LR = 91440
    private const val INS_TB = 45720

    /** 一段自定义几何最多攒多少个点：再多就断成下一段，免得一个畸形顶点表把整页 SVG 撑爆。 */
    private const val MAX_PATH_POINTS = 2048

    /** 判断背景形状是否照抄母版默认时要比对的填充属性号。 */
    private val BG_PROPS = intArrayOf(PptBinary.P_FILL_HITTEST, PptBinary.P_FILL_TYPE, PptBinary.P_FILL_COLOR, PptBinary.P_FILL_BACK_COLOR)

    class Out(val html: String, val pages: Int, val notes: List<String>)

    /** 计数攒在这里，最后汇成 notes——「哪些没画出来」必须说得出数，不能闷声丢。 */
    private class Ctx(val ppt: PptBinary, val cp: Int, val master: PptBinary.Rec?, val fonts: List<String>) {
        val notes = ArrayList<String>()
        var noRectText = 0
        var patched = 0
        var geom = 0
        /** 已按真实预设几何画出的自选图形数（圆/圆柱/剪角矩形等）。 */
        var geomReal = 0
        /** 母版上非占位符的装饰形状（页脚线/Logo/装饰块）画到页面的数量。 */
        var masterDrawn = 0
        /** 本页「带图元预览、又不是整页底图」的容器矩形（图表/OLE 的缓存图），单位 pt。 */
        var picBoxes: List<DoubleArray> = emptyList()
        /** 用自定义几何顶点画出轮廓的形状数（图表的面积块、折线）。 */
        var geomPath = 0
        var vector = 0
        var ole = 0
        var unresolvedColor = 0
        var totalColor = 0
        var inlineBytes = 0
        var droppedImage = 0
        var bgPhoto = 0
        val picUri = HashMap<String, String>()
        /**
         * 本页实际用的八色表（随页切换，见 [PptBinary.paletteFor]）。
         * 实测 37625.ppt 每页自带一张，全局取第一条会取到母版那张深色表，
         * 正文色和底色算成同一个——整页字全看不见。
         */
        var pal: IntArray = ppt.palette()
        /** 本页母版的形状表：片上形状没写垂直锚位/文本内缩时按占位符类型回它身上取。 */
        var masterShapes: List<PptBinary.EscherShape> = emptyList()
        var tables = 0
        var sequenced = 0
        var metaLabeled = 0
        /** 图元重放成功画出来的元素数 / 明确跳过的记录数（位图、渐变、图案刷），见 [EmfSvg]。 */
        var metaDrawn = 0
        var metaSkipped = 0
        /** 解开了但里面本来没可画内容的图元（只写了画布设置）。 */
        var metaEmpty = 0
        /** 形状写了图片索引但存储表/位置两种口径都取不到条目：记数，别留光边框。 */
        var blipMiss = 0
        /** 底色和这页正文配不成一对、按配色表换了档的页数（见 [contrastFix]）。 */
        var bgFixed = 0
        /** 默认字色和最终底色撞了、换了字色的页数。 */
        var fgFixed = 0
        /** 本页底色（整数 RGB），用来判「字色和底色撞了」；每页重算。 */
        var pageBg = 0xFFFFFF
        var colorFixed = 0
        /** 页尾兜底条的行内样式（字色随本页配色、衬底按底色深浅取反），每页重算。 */
        var flowStyle = ""
    }

    /** 整份文稿 → 一段 HTML；[maxPages] 之外的页不排，notes 里会写明排了几页。 */
    fun build(ppt: PptBinary, codepage: Int, maxPages: Int, onlyIndices: Set<Int>? = null): Out {
        val pages = ppt.pages(codepage)
        val ctx = Ctx(ppt, codepage, ppt.all(PptBinary.MAIN_MASTER).firstOrNull(), ppt.fonts())
        val sb = StringBuilder(64 * 1024)
        sb.append(CSS)
        var n = 0
        for ((idx, pg) in pages.withIndex()) {
            if (n >= maxPages) break
            if (onlyIndices != null && idx !in onlyIndices) continue
            n++
            sb.append(pageHtml(pg, ctx))
        }
        val notes = ArrayList(ctx.notes)
        if (onlyIndices == null && pages.size > n) notes.add("共 ${pages.size} 页，只排了前 $n 页")
        if (ctx.noRectText > 0) notes.add("${ctx.noRectText} 个有字的形状没写锚点，按出现顺序排在页面末尾")
        if (ctx.patched > 0) notes.add("${ctx.patched} 段文字没排进形状，按顺序补在页面末尾")
        if (ctx.tables > 0) notes.add("${ctx.tables} 页认成表格，按单元格还原成真表格排")
        if (ctx.sequenced > 0) notes.add("${ctx.sequenced} 页形状框互相压着，改成按阅读顺序竖排（避免模型看错）")
        if (ctx.metaLabeled > 0) notes.add("${ctx.metaLabeled} 处图元画不了，已把图元里的文字写进框里")
        if (ctx.blipMiss > 0) notes.add("${ctx.blipMiss} 处形状写了图片索引但取不到条目")
        if (ctx.metaEmpty > 0) notes.add("${ctx.metaEmpty} 处图元里没有可画内容（只有画布设置）")
        if (ctx.metaDrawn > 0) notes.add("${ctx.metaDrawn} 处 EMF/WMF 图元重放成矢量图" +
            (if (ctx.metaSkipped > 0) "，其中 ${ctx.metaSkipped} 条记录（位图/渐变/图案刷）画不了已跳过" else ""))
        if (ctx.colorFixed > 0) notes.add("${ctx.colorFixed} 处字色和底色撞了，改用本页默认字色（不然等于看不见）")
        if (ctx.geomReal > 0) notes.add("${ctx.geomReal} 个自选图形按真实预设几何画出（圆/圆柱/剪角矩形等）")
        if (ctx.masterDrawn > 0) notes.add("${ctx.masterDrawn} 处母版装饰（页脚线/Logo/装饰块）已铺到页面")
        if (ctx.geom > 0) notes.add("${ctx.geom} 个自选图形的几何本机还不支持，按矩形近似")
        if (ctx.geomPath > 0) notes.add("${ctx.geomPath} 个形状按自定义几何顶点画出轮廓")
        if (ctx.ppt.subStoreHits > 0) notes.add("${ctx.ppt.subStoreHits} 张图表取自 OLE 子文档自己的存储表")
        if (ctx.bgFixed > 0) notes.add("${ctx.bgFixed} 页底色与正文配不成一对，已按配色表换档")
        if (ctx.fgFixed > 0) notes.add("${ctx.fgFixed} 页默认字色与底色撞了，已换配色表另一档")
        if (ctx.vector > 0) notes.add("${ctx.vector} 处是 WMF/EMF/PICT 图元，本机还不能画（只占位）")
        if (ctx.ole > 0) notes.add("${ctx.ole} 处是嵌入对象（公式/图表），只写了名字没重画")
        if (ctx.droppedImage > 0) notes.add("${ctx.droppedImage} 张图太大没内联进去")
        if (ctx.unresolvedColor > 0) notes.add(
            "${ctx.unresolvedColor}/${ctx.totalColor} 个序号色查不到具体颜色，按不着色处理")
        return Out(sb.toString(), n, notes)
    }

    /**
     * .ppt 字节 → 逐页 JPEG（阻塞，不能在主线调用）。
     * 中间那份 HTML 只落缓存、渲完立刻删，不在设备上留文件。
     */
    fun render(context: Context, bytes: ByteArray, maxPages: Int, budgetMs: Long, log: DocRenderLog): Boolean {
        val started = System.currentTimeMillis()
        if (bytes.size > MAX_PPT_BYTES) {
            log.fatal = "这份 .ppt 有 ${bytes.size / 1024 / 1024}MB，超过本机排版上限 " +
                "${MAX_PPT_BYTES / 1024 / 1024}MB"
            log.finished.countDown()
            return false
        }
        val ppt = try {
            val cf = CompoundFile.open(bytes)
            PptBinary.open(cf) ?: run {
                log.fatal = "这份 .ppt 里没有 PowerPoint Document 流，排不出版"
                log.finished.countDown()
                return false
            }
        } catch (ex: Exception) {
            log.fatal = "本机排 .ppt 失败：${ex.message ?: ex.javaClass.simpleName}"
            log.finished.countDown()
            return false
        }
        val cp = PptBinary.codepageOf(CompoundFile.open(bytes))
        val native = PptCanvasRenderer.render(ppt, cp, maxPages, 1802)
        val combined = native.pages.toMutableMap()
        val fallbackIndices = native.unsupported.keys.sorted()
        native.unsupported.forEach { (i, why) -> log.log("原生回退第 ${i + 1} 页：$why") }
        if (fallbackIndices.isNotEmpty()) {
            val fallback = renderSubset(context, ppt, cp, fallbackIndices, budgetMs, log)
            combined.putAll(fallback)
        }
        val ordered = combined.toSortedMap().values.map { it.copyOf() }
        if (ordered.isEmpty()) {
            log.fatal = "这份 .ppt 一页都没排出来"
            log.finished.countDown()
            return false
        }
        log.pages.addAll(ordered)
        log.docBytes = bytes.size.toLong()
        log.note = listOfNotNull(log.note, "原生直渲 ${native.pages.size} 页，WebView 回退 ${combined.size - native.pages.size} 页")
            .joinToString(" · ")
        log.log("PPT 混合渲染 ${System.currentTimeMillis() - started}ms / 共 ${ordered.size} 页")
        log.finished.countDown()
        return true
    }

    /** 只把原生快通道不支持的页生成 HTML 并截图，页序按原页码回填。 */
    private fun renderSubset(
        context: Context, ppt: PptBinary, cp: Int, indices: List<Int>, budgetMs: Long, log: DocRenderLog
    ): Map<Int, ByteArray> {
        val out = build(ppt, cp, indices.size, indices.toSet())
        val f = File(context.cacheDir, "ppt-slides-${System.nanoTime()}.html")
        return try {
            f.writeText(out.html, Charsets.UTF_8)
            val sub = DocRenderLog()
            sub.onStage = log.onStage
            DocRenderer.render(context, Uri.fromFile(f), KIND, indices.size, budgetMs, sub)
            sub.logs.forEach { log.log(it) }
            sub.pageErrs.forEach { log.pageErrs.add(it) }
            if (sub.note != null) log.note = listOfNotNull(log.note, sub.note).joinToString(" · ")
            sub.pageOrder.zip(sub.pages).map { (i, bytes) -> indices[i] to bytes }.toMap()
        } catch (ex: Exception) {
            log.note = listOfNotNull(log.note, "部分页面 WebView 回退失败：${ex.message}").joinToString(" · ")
            emptyMap()
        } finally {
            runCatching { f.delete() }
        }
    }

    /** 排版壳只有 900×1600 可用（index.html 的 viewport 写死 900），整页按比例缩进去，不去动视口。 */
    private const val BOX_W_PX = 900.0
    private const val BOX_H_PX = 1600.0
    private const val PT_TO_PX = 96.0 / 72.0

    // 用户定的硬标准：**位置可以不准，字不许被切一半**。形状框/文本框/表格单元格一律不裁
    // （`overflow:visible`），装不下交给 docrender.js 的 fitBoxes 缩字兜底，页面框自己才裁。
    /**
     * 开头必须声明 UTF-8：这份 HTML 是以 `file://` 直接交给 WebView 的（[DocRenderer.render]），
     * 没有任何头部说明时 Chromium 对本地文件按 windows-1252 解，中文片子整篇变乱码
     * （实测导出稿里 Wingdings 项目符显示成「â—¼」）。写盘是 UTF-8，声明一句就对上了。
     */
    private val CSS = "<meta charset=\"utf-8\"><style>" +
        ".slide{position:relative;overflow:hidden;box-sizing:border-box;background:#fff;margin:0 auto}" +
        ".sh{position:absolute;box-sizing:border-box;overflow:visible}" +
        ".gp{position:absolute;left:0;top:0;width:100%;height:100%;overflow:visible;pointer-events:none}" +
        ".tx{position:absolute;left:0;top:0;right:0;bottom:0;box-sizing:border-box;overflow:visible;" +
        "display:flex;flex-direction:column;color:#000}" +
        ".pz{flex:0 0 auto;margin:0;padding:0}" +
        // 没对回形状的字排在满版照片之后：不给 z-index 就会被 `.sh` 压在底下（实测页 1 标题整个看不见）。
        // 颜色和衬底不写死：写死 `#000` 在白底照片上没问题，到深蓝/纯黑那两页就成了黑底黑字
        // （实测页 17/22），改成随本页配色，衬底按底色深浅取反，由 pageHtml 填 ctx.flowStyle。
        ".flow{position:relative;z-index:3;white-space:pre-wrap;margin:8px 12px 16px;padding:4px 8px}" +
        ".wt{position:absolute;white-space:pre;line-height:1;pointer-events:none}" +
        ".tb{position:absolute;z-index:2;border-collapse:collapse}" +
        ".tb td{border:1px solid #7f7f7f;padding:3px 6px;font-size:14px;vertical-align:top;" +
        "box-sizing:border-box}" +
        "img{display:block;width:100%;height:100%}" +
        "</style>"

    /** 一页 = 一个 `.slide`，形状按 [PptBinary.escherShapes] 的顺序叠（后写的压先写的，和 Z 序一致）。 */
    private fun pageHtml(pg: PptBinary.PageInfo, ctx: Ctx): String {
        val ppt = ctx.ppt
        val size = ppt.pageSize()
        val wPt = PptBinary.toPoints(size[0])
        val hPt = PptBinary.toPoints(size[1])
        val k = minOf(PT_TO_PX, BOX_W_PX / wPt, BOX_H_PX / hPt)
        val master = runCatching { ppt.masterOf(pg) }.getOrNull() ?: ctx.master
        ctx.pal = runCatching { ppt.paletteFor(pg, master) }.getOrDefault(ppt.palette())
        ctx.masterShapes = runCatching { ppt.escherShapes(master) }.getOrDefault(emptyList())
        val shapes = runCatching { ppt.escherShapes(pg.container) }.getOrDefault(emptyList())
        val bg = bgOf(shapes, ctx)
        ctx.flowStyle = flowStyle(bg, ctx)
        ctx.pageBg = Regex("#([0-9A-Fa-f]{6})").find(bg)?.groupValues?.get(1)?.toInt(16) ?: 0xFFFFFF
        val flow = StringBuilder()
        val sb = StringBuilder()
        // 图表/OLE 这类「带图元预览、又明显小于整页」的容器矩形，用来识别落在图表内部的纯文字标注。
        val pageArea = wPt * hPt
        ctx.picBoxes = shapes.filter { sp ->
            val bi = sp.fillBlipIndexes()
            if (sp.isDeleted || sp.isGroup || bi.isEmpty()) return@filter false
            val a = PptBinary.toPoints(sp.right - sp.left) * PptBinary.toPoints(sp.bottom - sp.top)
            a < 0.7 * pageArea && runCatching { ppt.pictureOf(bi.first()) }.getOrNull() != null
        }.map { doubleArrayOf(
            PptBinary.toPoints(it.left), PptBinary.toPoints(it.top),
            PptBinary.toPoints(it.right), PptBinary.toPoints(it.bottom)) }
        sb.append("<div class=\"slide\" style=\"width:").append(px(wPt, k)).append(";height:")
            .append(px(hPt, k)).append(";").append(bg).append(";color:").append(hex(textColor(ctx))).append("\">")
        // 母版里的「纯线段」（方格纸那种一个方向铺满、另一个方向厚度为 0、不填不贴图）是背景的背景，
        // 必须排在幻灯片背景照片之前：实测 WPS 第 1/3 页的整页照片是盖住网格的。
        val masterRest = ArrayList<PptBinary.EscherShape>()
        for (sp in ctx.masterShapes) {
            if (sp.isDeleted || sp.isGroup || sp.phType >= 0) continue
            if (sp.flags and PptBinary.SP_BACKGROUND != 0 && !sp.hasRect) continue
            val pureLine = (sp.right == sp.left || sp.bottom == sp.top) &&
                sp.props[PptBinary.P_FILL_COLOR] == null && sp.fillBlipIndexes().isEmpty()
            if (!pureLine) { masterRest.add(sp); continue }
            val blocks = runCatching { ppt.styledShape(sp.rec, ctx.cp, master, ctx.fonts) }.getOrDefault(emptyList())
            val body = shapeHtml(sp, blocks, picOf(sp, ctx), ctx, k)
            if (body.isNotEmpty()) { sb.append(body); ctx.masterDrawn++ }
        }
        // 背景形状那张照片自己没锚点（走不进下面的矩形循环），单独铺一层，且排在母版线段之上、正文之下。
        bgPicture(shapes, ctx)?.let {
            ctx.bgPhoto++
            sb.append("<div class=\"sh\" style=\"left:").append(px(0.0, k)).append(";top:")
                .append(px(0.0, k)).append(";width:").append(px(wPt, k))
                .append(";height:").append(px(hPt, k)).append(";\">")
                .append(mediaOf(it, ctx, whole = true, wPx = wPt * k, hPx = hPt * k)).append("</div>")
        }
        // 母版其余装饰（页脚线、Logo、装饰色块等不是占位符）放在幻灯片内容之前，保证压在最底层；
        // 标题/正文占位符仍由当前页自己画，避免重复。
        for (sp in masterRest) {
            val blocks = runCatching { ppt.styledShape(sp.rec, ctx.cp, master, ctx.fonts) }.getOrDefault(emptyList())
            val body = shapeHtml(sp, blocks, picOf(sp, ctx), ctx, k)
            if (body.isNotEmpty()) { sb.append(body); ctx.masterDrawn++ }
        }
        val drawn = StringBuilder()
        // 占位符形状自己只留指针时，字在文本表那条流里；按角色对回形状，位置才不是「全堆页尾」。
        val spare = ArrayList(pg.textBlocks)
        val items = ArrayList<Triple<PptBinary.EscherShape, List<PptBinary.StyledBlock>, PptBinary.Picture?>>()
        for (sp in shapes) {
            if (sp.isDeleted || sp.isGroup) continue
            var blocks = runCatching { ppt.styledShape(sp.rec, ctx.cp, master, ctx.fonts) }
                .getOrDefault(emptyList())
            // 底色/底图已经画在 `.slide` 上了，背景形状自己只在没有字可摆时才跳过——有字照样要摆出来。
            if (sp.flags and PptBinary.SP_BACKGROUND != 0 && blocks.none { it.text.isNotBlank() }) continue
            if (blocks.none { it.text.isNotEmpty() } && sp.phType >= 0) {
                val at = spare.indexOfFirst { b -> if (sp.phType == 0) b.role == 0 else b.role != 0 }
                if (at >= 0) {
                    val b = spare.removeAt(at)
                    val styleRole = if (sp.phType == 0) 0 else 1
                    val paras = runCatching { ppt.slwtParas(b, ctx.cp, master, ctx.fonts, styleRole) }.getOrDefault(emptyList())
                    if (paras.isNotEmpty()) blocks = listOf(PptBinary.StyledBlock(styleRole, paras, true))
                }
            }
            if (!sp.hasRect) {
                val body = blockHtml(blocks, ctx, k)
                if (body.isBlank()) continue
                ctx.noRectText++
                drawn.append(blocks.joinToString("") { it.text })
                flow.append(body)
                continue
            }
            val pic = picOf(sp, ctx)
            if (pic == null && sp.flags and PptBinary.SP_OLE != 0) {
                ctx.ole++
                if (!sp.hasProp(PptBinary.P_SHAPE_NAME) && blocks.none { it.text.isNotEmpty() }) continue
            }
            items.add(Triple(sp, blocks, pic))
        }
        // 这一页用哪种摆法，看形状摆出来读不读得懂——图是给模型看的，一堆互相压着的矩形
        // 只会让它读错（实测页 5 表格、页 17 图表散架）。能认出网格就还原成真表格，
        // 认不出但叠得厉害就按阅读顺序竖排，两者都不再硬拼绝对坐标。
        val cells = textCells(items, ctx)
        val table = tableOf(cells)
        val rendered = StringBuilder()
        when {
            table != null -> {
                ctx.tables++
                sb.append(tableHtml(table, ctx, k))
                cells.forEach { rendered.append(it.text) }
            }
            scrambled(cells) -> {
                ctx.sequenced++
                cells.sortedWith(compareBy({ it.top }, { it.left })).forEach {
                    rendered.append(it.text)
                    flow.append("<div class=\"flow\" style=\"").append(ctx.flowStyle).append("\">").append(esc(it.text).replace("\n", "<br>")).append("</div>")
                }
            }
            else -> for ((sp, blocks, pic) in items) {
                val body = shapeHtml(sp, blocks, pic, ctx, k)
                if (body.isEmpty()) continue
                sb.append(body)
                rendered.append(blocks.joinToString("") { it.text })
            }
        }
        // 表格/竖排只收「没挂图的带字框」；剩下的字（带图的形状里、或没聚进网格的零散框）
        // 一律补到页尾——改了摆法也不能让模型少看到一个字。
        run {
            val got = StringBuilder(norm(rendered.toString())).append(norm(flow.toString()))
            for ((_, blocks, _) in items) {
                val t = blocks.joinToString("") { it.text }
                val key = norm(t)
                if (key.isEmpty() || got.contains(key)) continue
                val body = blockHtml(blocks, ctx, k)
                if (body.isBlank()) continue
                ctx.patched++
                got.append(key)
                flow.append(body)
            }
        }
        drawn.append(rendered)
        // 文本表里的块：没对回形状、或对上了却因形状太小/没填充而根本没画出来的，补到页尾，一个字都不能丢。
        val have = StringBuilder(norm(drawn.toString())).append(norm(flow.toString()))
        for (b in pg.textBlocks) {
            val t = runCatching { ppt.slwtParas(b, ctx.cp, master, ctx.fonts) }
                .getOrDefault(emptyList()).joinToString("\n") { it.text }.trim()
            val key = norm(t)
            if (key.isEmpty() || have.contains(key)) continue
            ctx.patched++
            have.append(key)
            flow.append("<div class=\"flow\" style=\"").append(ctx.flowStyle).append("\">").append(esc(t)).append("</div>")
        }
        // 取词链路（pg.shapes）认得的字，自绘却没摆到形状里的一律补到页尾——宁可位置不对，也不能让模型看不到。
        for (st in pg.shapes) {
            val t = st.text.trim()
            if (t.length < 2) continue
            val key = norm(t)
            if (key.isEmpty() || have.contains(key)) continue
            ctx.patched++
            have.append(key)
            flow.append("<div class=\"flow\" style=\"").append(ctx.flowStyle).append("\">").append(esc(t)).append("</div>")
        }
        return contrastFix(sb.append(flow).append("</div>").toString(), ctx)
    }

    /**
     * 底色、默认字色和这页正文实际用的颜色，三者要能配成一对。
     *
     * 出过的三种错（都是「配对取错档」，不是颜色值本身的问题）：23884 有 8 页深紫底配默认黑字；
     * 37625 页 17 底色没声明（`0181=8000000` 是自指槽）却把默认字色取成白，白底白字；
     * 2cade 那类真深色页配白字——本来相配，不该动。
     *
     * 判据只看这一页自己：**底色不动**（底色是文件/PowerPoint 的决定，我改它就是给某份片子开小灶），
     * 只把「正文没写颜色时取的那一支默认字色」换成和底色反差最大的那一档。
     * 反差用亮度差算，不认具体颜色值、不认文件名，换一份片子同样成立。
     */
    private fun contrastFix(page: String, ctx: Ctx): String {
        val m = Regex("^<div class=\"slide\" style=\"([^\"]*)\"").find(page) ?: return page
        val bg = Regex("background:#([0-9A-Fa-f]{6})").find(m.groupValues[1])?.groupValues?.get(1)?.toInt(16)
            ?: return page
        return bgFgFix(page, bg, ctx)
    }

    /** 把页面默认字色拉成和底色反差最大的那一档（先在配色表里找，找不到就用黑/白）。 */
    private fun bgFgFix(page: String, bg: Int, ctx: Ctx): String {
        val head = Regex("^<div class=\"slide\" style=\"[^\"]*\"").find(page)?.value ?: return page
        val m = Regex("color:#([0-9A-Fa-f]{6})").find(head) ?: return page
        val fg = m.groupValues[1].toInt(16)
        if (kotlin.math.abs(lum(bg) - lum(fg)) >= 0.25) return page
        var alt = fg
        var best = kotlin.math.abs(lum(bg) - lum(fg))
        for (c in ctx.pal + intArrayOf(0x000000, 0xFFFFFF)) {
            val d = kotlin.math.abs(lum(bg) - lum(c))
            if (d > best) { best = d; alt = c }
        }
        if (alt == fg) return page
        ctx.fgFixed++
        return page.replaceFirst("color:" + hex(fg), "color:" + hex(alt))
    }

    private fun lum(c: Int): Double =
        (0.299 * ((c shr 16) and 0xFF) + 0.587 * ((c shr 8) and 0xFF) + 0.114 * (c and 0xFF)) / 255.0

    /**
     * 文本表 `TextHeaderAtom.textType` → Escher 占位符类型。
     *
     * 实测 37625.ppt：这份文件里 role 0 是标题、1 是正文（和 phType 直接相等），但页 1 那种标题片
     * 写的是 5/6（居中标题按正文/标题按正文），照老写法 `it.role == sp.phType` 一个都对不上，
     * 28 段全掉到页尾——标题就压在照片顶上。
     */
    private fun phOfRole(role: Int): Int = when (role) {
        0 -> 0       // 居中标题
        1 -> 1       // 实测这份文件的正文
        2 -> 1       // 正文
        3 -> 2       // 备注
        4 -> 3       // 其他
        5 -> 1       // 居中标题按正文 → 副标题落在正文框
        6 -> 0       // 标题按正文 → 还是标题框
        else -> role
    }

    /** 一个带字形状在页面上的位置（磅），用来判「这页是不是散架了」和还原表格。 */
    private class Cell(val top: Double, val left: Double, val w: Double, val h: Double, val text: String) {
        val bottom get() = top + h
        val right get() = left + w
    }

    private fun textCells(
        items: List<Triple<PptBinary.EscherShape, List<PptBinary.StyledBlock>, PptBinary.Picture?>>,
        ctx: Ctx
    ): List<Cell> = items.mapNotNull { (sp, blocks, pic) ->
        val t = blocks.joinToString("\n") { it.text }.trim()
        // 标题/正文占位符不参与表格：上一版把页 5 的标题「Vehicle Ownership」当成单元格塞进表里，
        // 人和模型都读不通（用户：「表格上面的标题都能变成表格里的内容了」）。
        if (t.isEmpty() || pic != null || sp.phType >= 0) return@mapNotNull null
        val b = sp.boundsUnits()
        val c = Cell(PptBinary.toPoints(b[1]), PptBinary.toPoints(b[0]),
            PptBinary.toPoints(b[2] - b[0]), PptBinary.toPoints(b[3] - b[1]), t)
        if (c.w > 4 && c.h > 2) c else null
    }

    /** 叠得太乱的页：两两比，重叠超过 30% 的对子有 3 组以上就算散架。 */
    private fun scrambled(cells: List<Cell>): Boolean {
        if (cells.size < 4) return false
        var pairs = 0
        for (i in cells.indices) for (j in i + 1 until cells.size) {
            val a = cells[i]; val b = cells[j]
            val ox = minOf(a.right, b.right) - maxOf(a.left, b.left)
            val oy = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
            if (ox <= 1.0 || oy <= 1.0) continue
            val small = minOf(a.w * a.h, b.w * b.h)
            if (small > 0 && ox * oy / small > 0.3) pairs++
        }
        return pairs >= 3
    }

    /**
     * 认表格：PowerPoint 97 的表格存成一堆单元格形状（实测 37625.ppt 页 5 官方是 6 行 3 列白底表格）。
     * 按顶边聚成行、按左边排成列，行≥2、列≥2、格子≥6 才认，认出来就出真 `<table>`。
     *
     * 额外要求**格子之间不许互相压着**：真表格的单元格是不重叠的矩形。上一版没这条，
     * 把组内源坐标（#105：那几个形状顶边全等、右边还甩到 859pt > 页宽 720）当成网格聚了出来，
     * 拼出一张行列错位的假表——用户原话「我就问你一句话，这是同一种东西吗」。
     * 宁可不认（交给竖排），也不能拿假结构骗视觉模型。
     */
    private fun tableOf(cells: List<Cell>): List<List<Cell>>? {
        if (cells.size < 6) return null
        for (i in cells.indices) for (j in i + 1 until cells.size) {
            val a = cells[i]; val b = cells[j]
            val ox = minOf(a.right, b.right) - maxOf(a.left, b.left)
            val oy = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
            if (ox > 1.0 && oy > 1.0 && ox * oy > 0.15 * minOf(a.w * a.h, b.w * b.h)) return null
        }
        val tol = (cells.map { it.h }.sorted().let { it[it.size / 2] } * 0.6).coerceAtLeast(4.0)
        val rows = ArrayList<MutableList<Cell>>()
        for (c in cells.sortedWith(compareBy({ it.top }, { it.left }))) {
            val row = rows.lastOrNull()
            if (row != null && kotlin.math.abs(c.top - row.first().top) <= tol) row.add(c)
            else rows.add(mutableListOf(c))
        }
        if (rows.size < 2) return null
        val cols = rows.maxOf { it.size }
        if (cols < 2) return null
        if (rows.count { it.size == cols } < rows.size * 0.6) return null
        return rows.map { r -> r.sortedBy { it.left } }
    }

    private fun tableHtml(rows: List<List<Cell>>, ctx: Ctx, k: Double): String {
        val left = rows.minOf { it.first().left }
        val top = rows.minOf { it.first().top }
        val sb = StringBuilder("<table class=\"tb\" style=\"left:")
            .append(px(left, k)).append(";top:").append(px(top, k))
            // 字色跟着本页配色默认色走：深蓝那页原文没写颜色、默认是 tx1＝白，
            // 表格自己硬写 #000 就变成深蓝底黑字（实测截图里那片蓝页读不了）。
            .append(";color:").append(hex(textColor(ctx))).append("\">")
        for (r in rows) {
            sb.append("<tr>")
            for (c in r) sb.append("<td style=\"width:").append(px(c.w, k)).append("\">")
                .append(esc(c.text).replace("\n", "<br>")).append("</td>")
            sb.append("</tr>")
        }
        return sb.append("</table>").toString()
    }

    /** 一个形状的 HTML；既没图、又没字、也没填充时返回空串（不占层）。 */
    private fun shapeHtml(
        sp: PptBinary.EscherShape,
        blocks: List<PptBinary.StyledBlock>,
        pic: PptBinary.Picture?,
        ctx: Ctx,
        k: Double
    ): String {
        val b = sp.boundsUnits()
        val w = PptBinary.toPoints(b[2] - b[0])
        val h = PptBinary.toPoints(b[3] - b[1])
        // 自定义几何解得出轮廓的形状（图表的面积/折线就是这么存的），零宽或零高也照样要画：
        // 实测 37625.ppt 页 17 的 8 条刻度线写 `7x0pt`、横轴线写 `500x0pt`，早先那句
        // 「宽或高为 0 就丢」把它们整批丢了，官方图上那圈刻度就没了。
        val path = pathSvgOf(sp, ctx, k) ?: lineSvgOf(sp, ctx, k)
        if ((w <= 0 || h <= 0) && path == null) return ""
        val pad = if (path == null) 0.0 else 3.0
        val geo = StringBuilder()
            .append("left:").append(px(PptBinary.toPoints(b[0]) - pad, k))
            .append(";top:").append(px(PptBinary.toPoints(b[1]) - pad, k))
            .append(";width:").append(px(w + pad * 2, k))
            .append(";height:").append(px(h + pad * 2, k))
        if (sp.rotationDeg != 0.0) geo.append(";transform:rotate(").append(num(sp.rotationDeg)).append("deg)")
        val geomId = sp.prop(0x380)
        // 预设几何（圆/圆柱/剪角矩形等）用同一套 OfficeArt SVG 画；方框只负责定位，文字仍叠在上层。
        val preset = if (path == null && pic == null && sp.flags and PptBinary.SP_OLE == 0 &&
            geomId in setOf(1, 2, 12, 22) &&
            (sp.hasProp(PptBinary.P_FILL_COLOR) || sp.hasProp(PptBinary.P_LINE_COLOR) || sp.hasProp(PptBinary.P_FILL_TYPE)))
            OfficeArtSvg.dataUri(sp) else null
        // 轮廓自己带填充和描边时，方框样式不再叠第二遍，不然斜面上会压出一圈矩形边。
        val box = when {
            path != null -> ""
            preset != null -> "background-image:url(\"$preset\");background-size:100% 100%;background-repeat:no-repeat;"
            else -> fillLineStyle(sp, ctx, k, omitFill = pic != null && mediaType(pic) == null)
        }
        val media = StringBuilder()
        if (path != null) { media.append(path); ctx.geomPath++ }
        else if (pic != null) media.append(mediaOf(pic, ctx, wPx = (w + pad * 2) * k, hPx = (h + pad * 2) * k))
        else if (sp.flags and PptBinary.SP_OLE != 0) media.append(phBox("嵌入对象：" + sp.name()))
        else if (sp.fillBlipIndexes().isNotEmpty())
            // 只有边框、里面什么都没有＝最容易被当成「文件本来如此」的失败，必须写出来。
            media.append(phBox("图片索引 " + sp.fillBlipIndexes().joinToString("/") + " 在本机取不到条目"))
        val text = blockHtml(blocks, ctx, k)
        if (box.isEmpty() && media.isEmpty() && text.isEmpty()) return ""
        if (preset != null) ctx.geomReal++
        else if (path == null && pic == null && geomId != null && geomId != 10 && !OfficeArtSvg.supports(geomId)) ctx.geom++
        else if (path == null && pic == null && sp.hasProp(PptBinary.P_GEOM_PATH)) ctx.geom++
        val out = StringBuilder("<div class=\"sh\"")
        // 占位符打个号：回归只该管占位符互压，图表内部那些坐标轴小框本来就叠在网格上，不该误伤。
        if (sp.phType >= 0) out.append(" data-ph=\"").append(sp.phType).append("\"")
        out.append(" style=\"").append(geo).append(";").append(box).append("\">")
        out.append(media)
        if (text.isNotEmpty()) out.append("<div class=\"tx\" style=\"").append(textStyle(sp, ctx, k)).append("\">")
            .append(text).append("</div>")
        return out.append("</div>").toString()
    }

    /**
     * 页面底色。判据全部照 LibreOffice，不给某一份片子开小灶：
     *
     * ① `SvxMSDffManager::MSO_CLR_ToColor`：**序号色查不到时，`fillColor` 兜底白**（`lineColor` 兜底黑）。
     * ② `DffPropertyReader::ApplyFillAttributes`：填充位先过 `IsHardAttribute(DFF_Prop_fFilled)`——
     *    从母版样式继承来的属性不算这一页自己的决定。落到文件上的可操作判据：
     *    **背景形状的填充属性和母版背景形状逐字节相同＝没改过＝不声明**。
     * ③ `0181=8000000` 即 LO 的 `#define PPT_COLSCHEME_HINTERGRUND (0x08000000)`——
     *    「跟随配色表背景」的**自指**引用，用底色解释底色，按①当作查不到。
     *
     * 合起来：用户真填过背景时写的是显式 RGB（或指向别的配色槽位），照它画；
     * 没填过的页（实测 37625.ppt 全 29 页背景形状都逐字节照抄母版）就是纸白。
     * 没有背景形状的文件（实测 2cade 那份）仍回落到配色表第 0 项，那种页正文是白字，兜白会白字白底。
     */
    private fun bgOf(shapes: List<PptBinary.EscherShape>, ctx: Ctx): String {
        val bg = shapes.firstOrNull { it.flags and PptBinary.SP_BACKGROUND != 0 && !it.isDeleted }
        if (bg == null) return "background:" + hex(ctx.pal.getOrNull(0) ?: 0xFFFFFF)
        return "background:" + hex(bgColor(bg, ctx) ?: 0xFFFFFF)
    }

    /** 背景形状到底声明了什么底色；没声明返回 null（由 [bgOf] 兜纸白）。 */
    private fun bgColor(bg: PptBinary.EscherShape, ctx: Ctx): Int? {
        val ref = bg.colorOf(PptBinary.P_FILL_COLOR) ?: return fillOf(bg, ctx)
        if (ref.indexed && ref.index == 0) return null          // ③ 自指引用不含颜色
        if (sameAsMasterBg(bg, ctx)) return null                // ② 照抄母版＝这页没改过
        return colorOf(ref, ctx)                                // ① 查得到就用，查不到返回 null 兜白
    }

    /** 背景形状的填充属性是否和母版背景形状逐字节相同（相同＝继承默认，不算本页的决定）。 */
    private fun sameAsMasterBg(bg: PptBinary.EscherShape, ctx: Ctx): Boolean {
        val m = ctx.masterShapes.firstOrNull { it.flags and PptBinary.SP_BACKGROUND != 0 && !it.isDeleted }
            ?: return false
        return BG_PROPS.all { bg.prop(it) == m.prop(it) }
    }

    /**
     * 整页那张底图：背景形状（flags 带 `SP_BACKGROUND`）填充引用的位图。
     * 实测 37625.ppt 的街景照就是这么挂的——`0x0104` 没写，图在 `0x0186` 上。
     * 图元文件不当底图（本机画不了，铺满整页只剩一块灰占位框，比空白更误导）。
     */
    private fun bgPicture(shapes: List<PptBinary.EscherShape>, ctx: Ctx): PptBinary.Picture? {
        for (sp in shapes) {
            if (sp.isDeleted || sp.flags and PptBinary.SP_BACKGROUND == 0) continue
            rasterOf(sp, ctx)?.let { return it }
        }
        return null
    }

    /** 形状显示的那张图（含图案/纹理填充）；图元文件也照原样返回，由 [mediaOf] 出占位框。 */
    private fun picOf(sp: PptBinary.EscherShape, ctx: Ctx): PptBinary.Picture? {
        val idx = sp.fillBlipIndexes()
        for (i in idx) {
            val p = runCatching { ctx.ppt.pictureOf(i) }.getOrNull() ?: continue
            // 存储表里有空槽和 0KB 的 1 像素点阵图（实测 37625 第 19~25 项），那不是照片。
            if (p.bytes.size < 64) continue
            return p
        }
        // 写了图片索引却一张都取不到：记下来，让形状自己标一句，别留个光边框（用户禁静默降级）。
        if (idx.isNotEmpty()) ctx.blipMiss += idx.size
        return null
    }

    private fun rasterOf(sp: PptBinary.EscherShape, ctx: Ctx): PptBinary.Picture? =
        picOf(sp, ctx)?.takeIf { mediaType(it) != null }

    /**
     * 形状填充色。判据照 LibreOffice `DffPropertyReader::ApplyFillAttributes`：
     * **填不填看 `fNoFillHitTest(0x01BF)` 的 0x10 位**，没写这个属性才退回「写了填充色就算」；
     * 填充类型 `0x0180` **缺省按实心**（`GetPropertyValue(DFF_Prop_fillType, mso_fillSolid)`），
     * 0（没指定）也当实心——实测 37625.ppt 页 17 那块黄色面积就写 `01BF=100010 0180=0 0181=8000004`，
     * 官方是填的；同页那条红线写 `01BF=100000`（0x10 位没置）＝不填，正好是折线不是色块。
     * 2/3/4 是图案/纹理/居中图，图走 [picOf]，这里不涂纯色；5 是「用页面底色」，涂了会在
     * 图上盖一片和底色同色的板子，也不涂。
     *
     * 早先「只有 `0180==1` 才填」是为了压住表格页那堆黑块，真凶其实是 `dif()` 写反和 F010 锚点
     * 字段序（都已修）；留着这条判据反而把该填的也砍了（23884 那份整份文件不写 0180）。
     */
    /**
     * 自定义几何（[MS-ODRAW] `pGeometry`：属性 `0x0144/0x0142/0x0143` + 复杂值 `0x0145` 顶点、
     * `0x0146` 段操作码）→ 内联 SVG 轮廓。图表那些面积块/折线不是矩形，锚点只是它的外框。
     *
     * 顶点**按操作码顺序消耗**，实测 37625.ppt 页 17 的面积块：44 个操作码
     * `0x4000`(起点) → `0xAC00`×21 + `0x0001`×20 → `0x6001`(封口) → `0x8000`(结束)，
     * 只吃掉 21 个顶点（起点 1 + 连线 20），说明 `0xAC00/0x6001/0x8000` 这些带高位的标记不占点。
     * 点数对不上（还有顶点没用完或不够用）就整条返回 null 退回方框画法——画歪比不画更误导。
     */
    private fun pathSvgOf(sp: PptBinary.EscherShape, ctx: Ctx, k: Double): String? {
        // 外框宽高为 0 的（刻度线、轴线）靠本地坐标范围撑起 viewBox，否则 SVG 高度 0 什么都看不见。
        val bw = PptBinary.toPoints(sp.boundsUnits()[2] - sp.boundsUnits()[0])
        val bh = PptBinary.toPoints(sp.boundsUnits()[3] - sp.boundsUnits()[1])
        if (bw <= 0 && bh <= 0) return null
        if (sp.prop(PptBinary.P_GEOM_PATH) != 4) return null
        val vb = sp.complex[PptBinary.P_GEOM_VERTICES] ?: return null
        val sg = sp.complex[PptBinary.P_GEOM_SEGMENTS] ?: return null
        val vw = (sp.prop(PptBinary.P_GEOM_RIGHT) ?: 0).toDouble()
        val vh = (sp.prop(PptBinary.P_GEOM_BOTTOM) ?: 0).toDouble()
        if (vw <= 0.0 || vh <= 0.0) return null
        val pts = ArrayList<DoubleArray>()
        var i = if (vb.size >= 6) 6 else 0
        while (i + 3 < vb.size) {
            pts.add(doubleArrayOf(shortAt(vb, i).toDouble(), shortAt(vb, i + 2).toDouble()))
            i += 4
        }
        val ops = ArrayList<Int>()
        var j = if (sg.size >= 6) 6 else 0
        while (j + 1 < sg.size) { ops.add(shortAt(sg, j) and 0xFFFF); j += 2 }
        if (pts.size < 2 || ops.isEmpty()) return null
        val frs = ArrayList<ArrayList<DoubleArray>>()
        var cur: ArrayList<DoubleArray>? = null
        var at = 0
        for (op in ops) {
            if (op == 0x8000) break
            val take = when {
                op == 0x4000 -> 1
                (op and 0xFF00) == 0 && (op and 0xFF) == 1 -> 1
                (op and 0xFF00) == 0 && (op and 0xFF) in 2..6 -> if ((op and 0xFF) <= 4) 3 else 2
                else -> 0
            }
            if (take == 0) continue
            if (at + take > pts.size) break
            var f = cur
            if (op == 0x4000 || f == null || f.size >= MAX_PATH_POINTS) {
                f = ArrayList()
                frs.add(f)
                cur = f
            }
            for (q in 0 until take) f.add(pts[at + q])
            at += take
        }
        // 有些文件段码没把全部顶点消耗完（实测 23884 大量形状如此）：剩下的点按折线接上，
        // 近似轮廓也远胜退回一个矩形；只有连两个点都没有才放弃。
        if (at < pts.size && cur != null) {
            for (q in at until pts.size) cur.add(pts[q])
        }
        if (frs.isEmpty()) return null
        val sx = 1000.0 / vw
        val sy = 1000.0 / vh
        val d = StringBuilder()
        for (f in frs) {
            if (f.size < 2) continue
            d.append("M").append(num(f[0][0] * sx)).append(",").append(num(f[0][1] * sy))
            for (q in 1 until f.size) d.append("L").append(num(f[q][0] * sx)).append(",")
                .append(num(f[q][1] * sy))
            val a = f.first()
            val z = f.last()
            if (z[0] == a[0] && z[1] == a[1]) d.append("Z")
        }
        if (d.isEmpty()) return null
        val fill = fillOf(sp, ctx)
        // 不描边的判据是线色的 isTransparent（colorOf 已回 null），
        // 之前用 `LineStyle==1` 当「无线」是反的——1 就是实线，方格纸因此整片没画。
        val line = lineOf(sp, ctx)
        if (fill == null && line == null) return null      // 又不填又不描：画了也是隐形板子，留给方框通道
        val lw = sp.prop(PptBinary.P_LINE_WIDTH)
        val lwPt = if (lw == null || lw <= 0) 1.0 else maxOf(0.4, PptBinary.emuToPoints(lw))
        return "<svg class=\"gp\" viewBox=\"0 0 1000 1000\" preserveAspectRatio=\"none\"><path d=\"" + d +
            "\" fill=\"" + (if (fill == null) "none" else hex(fill)) + "\"" +
            (if (line == null) " stroke=\"none\"" else " stroke=\"" + hex(line) +
                "\" stroke-width=\"" + num(lwPt * k) + "\" vector-effect=\"non-scaling-stroke\"") +
            "/></svg>"
    }

    /**
     * 零宽或零高的「线」：PowerPoint 97 的图表刻度线就是这么存的——实测 37625.ppt 页 17
     * 8 条刻度写 `(142,437) 7x0pt`、横轴线写 `500x0pt`、纵轴线 `0x258pt`。方框通道会把 0 塌没，
     * 这里按线心画一条 SVG（viewBox 用磅，和外面 `pad` 对齐，线宽直接是磅）。
     */
    private fun lineSvgOf(sp: PptBinary.EscherShape, ctx: Ctx, k: Double): String? {
        val b = sp.boundsUnits()
        val w = PptBinary.toPoints(b[2] - b[0])
        val h = PptBinary.toPoints(b[3] - b[1])
        if (w < 0 || h < 0 || (w > 0 && h > 0 && sp.complex.containsKey(PptBinary.P_GEOM_VERTICES))) return null
        // 图片/嵌入对象/有填充的形状不能当连接线截走，否则图表快照和文字框会被一条线替代。
        if (sp.fillBlipIndexes().isNotEmpty() || sp.flags and PptBinary.SP_OLE != 0) return null
        val filled = sp.prop(PptBinary.P_FILL_HITTEST)?.let { it and 0x10 != 0 } ?: sp.hasProp(PptBinary.P_FILL_COLOR)
        if (filled) return null
        val line = lineOf(sp, ctx) ?: return null
        val lw = sp.prop(PptBinary.P_LINE_WIDTH)
        val lwPt = if (lw == null || lw <= 0) 1.0 else maxOf(0.4, PptBinary.emuToPoints(lw))
        var x1 = 3.0; var y1 = 3.0; var x2 = w + 3; var y2 = h + 3
        if (sp.flags and PptBinary.SP_FLIP_H != 0) { x1 = x2.also { x2 = x1 } }
        if (sp.flags and PptBinary.SP_FLIP_V != 0) { y1 = y2.also { y2 = y1 } }
        val d = "M" + num(x1) + "," + num(y1) + " L" + num(x2) + "," + num(y2)
        val arrows = StringBuilder()
        fun arrowAt(x: Double, y: Double, fromX: Double, fromY: Double) {
            val ang = kotlin.math.atan2(y - fromY, x - fromX)
            val size = maxOf(6.0, lwPt * 4)
            val back = size * 1.4
            val wing = size * 0.55
            val bx = x - kotlin.math.cos(ang) * back
            val by = y - kotlin.math.sin(ang) * back
            val p1x = bx + kotlin.math.cos(ang + Math.PI / 2) * wing
            val p1y = by + kotlin.math.sin(ang + Math.PI / 2) * wing
            val p2x = bx + kotlin.math.cos(ang - Math.PI / 2) * wing
            val p2y = by + kotlin.math.sin(ang - Math.PI / 2) * wing
            arrows.append("<polygon points=\"").append(num(x)).append(',').append(num(y)).append(' ')
                .append(num(p1x)).append(',').append(num(p1y)).append(' ')
                .append(num(p2x)).append(',').append(num(p2y)).append("\" fill=\"").append(hex(line)).append("\"/>")
        }
        if ((sp.prop(PptBinary.P_LINE_START_ARROW) ?: 0) != 0) arrowAt(x1, y1, x2, y2)
        if ((sp.prop(PptBinary.P_LINE_END_ARROW) ?: 0) != 0) arrowAt(x2, y2, x1, y1)
        return "<svg class=\"gp\" viewBox=\"0 0 " + num(w + 6) + " " + num(h + 6) +
            "\" preserveAspectRatio=\"none\"><path d=\"" + d + "\" fill=\"none\" stroke=\"" + hex(line) +
            "\" stroke-width=\"" + num(lwPt) + "\" stroke-linecap=\"round\"/>" + arrows + "</svg>"
    }

    private fun shortAt(b: ByteArray, at: Int): Int =
        (((b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)).toShort()).toInt()

    private fun fillOf(sp: PptBinary.EscherShape, ctx: Ctx): Int? {
        val bits = sp.prop(PptBinary.P_FILL_HITTEST)
        val filled = if (bits == null) sp.hasProp(PptBinary.P_FILL_COLOR) else bits and 0x10 != 0
        if (!filled) return null
        when (sp.prop(PptBinary.P_FILL_TYPE)) {
            2, 3, 4, 5 -> return null
            else -> Unit
        }
        return colorOf(sp.colorOf(PptBinary.P_FILL_COLOR), ctx)
    }

    /** 色号解析（序号色查不到就计入 notes），返回 null 表示不着色。 */
    private fun colorOf(c: PptBinary.ColorRef?, ctx: Ctx): Int? {
        if (c == null) return null
        if (c.indexed && c.index >= 0xFFFF) return null   // 序号写了「未指定」，不算查不到
        ctx.totalColor++
        val v = runCatching { ctx.ppt.colorOf(c, ctx.pal) }.getOrNull()
        if (v == null) ctx.unresolvedColor++
        return v
    }

    /**
     * 描边色。「不描边」在 [MS-PPT] 里由线色的 isTransparent 表达（上面 `colorOf` 已经回 null）；
     * `LineStyle`(0x01C4) 的 1/2/3/4 是实线/细线/粗线/双线，**都属于要画**，不能拿 1 当「无线」——
     * 之前那样写，母版方格纸那六十多条实线整片没画出来。
     */
    private fun lineOf(sp: PptBinary.EscherShape, ctx: Ctx): Int? {
        // 图表/图片内部的纯文字标注（实测 t.ppt 第 25 页的 Baseline / Reduction scenario）：
        // 文件给它们写了线色，WPS 只画字不画框，照画就在图上多出两个空框。
        if (sp.fillBlipIndexes().isEmpty()) {
            val b = sp.boundsUnits()
            val l = PptBinary.toPoints(b[0]); val t = PptBinary.toPoints(b[1])
            val r = PptBinary.toPoints(b[2]); val bo = PptBinary.toPoints(b[3])
            if (ctx.picBoxes.any { it[0] <= l && it[1] <= t && it[2] >= r && it[3] >= bo }) return null
        }
        return colorOf(sp.colorOf(PptBinary.P_LINE_COLOR), ctx)
    }

    /**
     * 形状的填充 + 边线。边线只在明确写了线色时画——文本框默认无线，靠「没写」区分。
     * [omitFill]＝这块底色不该画：图表框那种「整块 accent 底色 + 里面一张图元」，图元本机画不出来，
     * 底色照画就是一大片青绿/黑（真机截图里那些绿块黑块），只留虚线提示框反而更贴近原样。
     */
    private fun fillLineStyle(sp: PptBinary.EscherShape, ctx: Ctx, k: Double, omitFill: Boolean = false): String {
        val sb = StringBuilder()
        if (!omitFill) fillOf(sp, ctx)?.let { sb.append("background:").append(hex(it)) }
        val lc = lineOf(sp, ctx) ?: return sb.toString()
        val lw = sp.prop(PptBinary.P_LINE_WIDTH)
        val wPt = if (lw == null || lw <= 0) 1.0 else maxOf(0.4, PptBinary.emuToPoints(lw))
        val dash = when (sp.prop(PptBinary.P_LINE_DASHING)) {
            2, 4, 6 -> "dashed"
            3, 5, 7 -> "dotted"
            else -> "solid"
        }
        return sb.append(";border:").append(px(wPt, k)).append(" ").append(dash).append(" ").append(hex(lc)).toString()
    }

    /** 浏览器能直接解的类型；图元文件、TIFF、缺 BMP 文件头的点阵图返回 null（本机画不了）。 */
    private fun mediaType(pic: PptBinary.Picture): String? {
        val bmp = pic.bytes.size > 14 && pic.bytes[0] == 'B'.code.toByte() && pic.bytes[1] == 'M'.code.toByte()
        return when (pic.type) {
            PptBinary.BLIP_PNG -> "image/png"
            PptBinary.BLIP_JPEG, 0xF02A -> "image/jpeg"
            PptBinary.BLIP_DIB -> if (bmp) "image/bmp" else null
            else -> null
        }
    }

    /**
     * 图内联成 data URI；图元文件、TIFF、超预算的位图改画一个写明原因的占位框。
     *
     * 同一张图（母版底图几页共用一项）只编一次 base64、只算一次内联预算——不然 29 页照片会把
     * 排版页自己撑崩。[whole] = 当整页底图用：超预算就干脆不画，不能拿灰框盖住一整页。
     */
    /**
     * 图元里的文字铺成 HTML 覆盖层（绝对定位在形状框内）。
     * 为什么不留在 svg 里：真机实测 Android WebView 把 SVG `<text>` 光栅化时字号被放大几十倍，
     * 靛蓝字糊成一整块盖住图表；HTML 文字走 html2canvas 的常规路径没问题。
     */
    private fun textOverlay(o: WmfSvg.Out, wPx: Double, hPx: Double): String {
        if (o.texts.isEmpty() || wPx <= 0 || hPx <= 0) return ""
        val b = o.box
        val bw = b[2]; val bh = b[3]
        if (bw <= 0 || bh <= 0) return ""
        // svg 会被拉伸到形状框（preserveAspectRatio=none），字不能等比拉伸，取两个方向里的小者。
        val fsScale = minOf(wPx / bw, hPx / bh)
        val sb = StringBuilder()
        for (t in o.texts) {
            val v = t.color
            val rgb = ((v and 0xFF) shl 16) or (v and 0xFF00) or ((v shr 16) and 0xFF)
            sb.append("<div class=\"wt\" style=\"left:").append(num((t.x - b[0]) / bw * 100.0))
                .append("%;top:").append(num((t.y - b[1]) / bh * 100.0))
                .append("%;font-size:").append(num(t.size * fsScale))
                .append("px;color:").append(hex(rgb)).append(";\">").append(esc(t.text)).append("</div>")
        }
        return sb.toString()
    }

    private fun mediaOf(pic: PptBinary.Picture, ctx: Ctx, whole: Boolean = false,
                        wPx: Double = 0.0, hPx: Double = 0.0): String {
        val mime = mediaType(pic)
        if (mime == null) {
            // 图元先试着重放成矢量图：EMF 走 [EmfSvg]，WMF 走 [WmfSvg]（23884 那份 73 个全是 WMF）。
            // 返回的 svg 为空串＝「解开了但里面本来没东西可画」（实测 23884 有 3 个只写画布设置的空 WMF），
            // 这种要照实说，不能写成「本机还不能画」。
            var svg = ""
            var replaySkipped = 0
            var words = ""
            var tried = false
            if (pic.type == PptBinary.BLIP_EMF) {
                tried = true
                runCatching { EmfSvg.svg(pic.bytes) }.getOrNull()?.let { svg = it.svg; replaySkipped = it.skipped }
            } else if (pic.type == PptBinary.BLIP_WMF) {
                tried = true
                runCatching { WmfSvg.svg(pic.bytes) }.getOrNull()?.let {
                    svg = it.svg; replaySkipped = it.skipped
                    // Android 的 SVGImage 会把 <text> 放大几十倍（真机实测），WMF 的文字改由 HTML 层铺。
                    words = textOverlay(it, wPx, hPx)
                }
            }
            if (tried) {
                if (svg.isNotEmpty()) {
                    ctx.metaDrawn++
                    ctx.metaSkipped += replaySkipped
                    return svg + words
                }
                ctx.metaEmpty++
                return if (whole) "" else phBox("这张图元里没有可画内容（只有画布设置）")
            }
            val isVector = pic.type == PptBinary.BLIP_WMF || pic.type == PptBinary.BLIP_EMF ||
                pic.type == PptBinary.BLIP_PICT
            if (isVector) ctx.vector++
            if (whole) return ""
            val head = when (pic.type) {
                PptBinary.BLIP_WMF -> "WMF 图元（本机还不能画）"
                PptBinary.BLIP_EMF -> "EMF 图元（本机还不能画）"
                PptBinary.BLIP_PICT -> "PICT 图（本机还不能画）"
                PptBinary.BLIP_TIFF -> "TIFF 图（浏览器解不了）"
                else -> "位图缺 BMP 文件头（本机还不认）"
            }
            // 图表的文字只在这张图元里面（实测 37625.ppt 一个图表 226 条 EMR_EXTTEXTOUTW）。
            // 光留一句「画不了」等于图上一片空白，模型看不出这里有什么；抠出来写进框里。
            val labels = runCatching { MetaText.labels(pic.bytes) }.getOrDefault(emptyList())
            if (labels.isEmpty()) return phBox(head)
            ctx.metaLabeled++
            return phBox(head + "，内含文字：" + labels.joinToString(" / ").take(600))
        }
        ctx.picUri[pic.uid]?.let { return "<img src=\"" + it + "\" alt=\"\">" }
        val enc = pic.bytes.size * 4 / 3 + 8
        if (pic.bytes.size > MAX_IMAGE_BYTES || ctx.inlineBytes + enc > MAX_INLINE_BYTES) {
            ctx.droppedImage++
            return if (whole) "" else phBox("图片 ${pic.bytes.size / 1024}KB，太大没内联")
        }
        ctx.inlineBytes += enc
        // 用 java.util.Base64（minSdk 26 起有）而不是 android.util.Base64：后者在 JVM 单测里是「未 mock」直接抛。
        val uri = "data:$mime;base64," + java.util.Base64.getEncoder().encodeToString(pic.bytes)
        ctx.picUri[pic.uid] = uri
        return "<img src=\"" + uri + "\" alt=\"\">"
    }

    private fun phBox(label: String): String =
        "<div style=\"position:absolute;left:0;top:0;right:0;bottom:0;box-sizing:border-box;display:flex;" +
            "align-items:center;justify-content:center;text-align:center;padding:6px;color:#8a8a8a;" +
            "font:11px sans-serif;border:1px dashed #c9c9c9\">" + esc(label) + "</div>"

    /**
     * 文本框的内缩进 / 垂直对齐 / 是否折行，单位换成 CSS（内缩进是 EMU，锚点是 1/8 磅）。
     *
     * 片上的占位符形状只写了几何，锚位和内缩全留在母版同类型形状上（实测 37625.ppt 的
     * 片上标题 `锚位=null`、母版同位 `锚位=2`），所以按 [PptBinary.EscherShape.phType] 回母版补。
     */
    private fun textStyle(sp: PptBinary.EscherShape, ctx: Ctx, k: Double): String {
        val mm = if (sp.phType >= 0) ctx.masterShapes.firstOrNull { it.phType == sp.phType } else null
        fun prop(id: Int): Int? = sp.prop(id) ?: mm?.prop(id)
        val l = PptBinary.emuToPoints(prop(PptBinary.P_TEXT_LEFT) ?: INS_LR)
        val r = PptBinary.emuToPoints(prop(PptBinary.P_TEXT_RIGHT) ?: INS_LR)
        val t = PptBinary.emuToPoints(prop(PptBinary.P_TEXT_TOP) ?: INS_TB)
        val b = PptBinary.emuToPoints(prop(PptBinary.P_TEXT_BOTTOM) ?: INS_TB)
        val sb = StringBuilder("padding:").append(px(t, k)).append(" ").append(px(r, k)).append(" ")
            .append(px(b, k)).append(" ").append(px(l, k))
        sb.append(";color:").append(hex(textColor(ctx)))
        when (prop(PptBinary.P_TEXT_ANCHOR) ?: 0) {
            1 -> sb.append(";justify-content:center")
            2 -> sb.append(";justify-content:flex-end")
        }
        if ((prop(PptBinary.P_TEXT_WRAP) ?: 0) == 2) sb.append(";white-space:nowrap")
        return sb.toString()
    }

    /** 亮度（0..1），只用来判「字和底色分不分得开」。 */
    private fun luminance(v: Int): Double =
        (0.299 * ((v shr 16) and 0xFF) + 0.587 * ((v shr 8) and 0xFF) + 0.114 * (v and 0xFF)) / 255.0

    /**
     * 字色能不能看见。实测页 22 文件自己就是**黑底（bg1=000000）+ 黑字**（正文样式写死 0xFE000000），
     * 照原样画出来就是一页看不见的字——那等于没输出。所以撞上时退回本页默认字色（tx1）并计数，
     * notes 里明说改了几处，不闷声改内容。
     */
    private fun readable(c: Int?, ctx: Ctx): Int? {
        if (c == null) return null
        if (kotlin.math.abs(luminance(c) - luminance(ctx.pageBg)) >= 0.2) return c
        val alt = textColor(ctx)
        if (kotlin.math.abs(luminance(alt) - luminance(ctx.pageBg)) >= 0.2) {
            ctx.colorFixed++
            return alt
        }
        return c
    }

    /** 页尾兜底条的样式：字色用本页配色默认色，衬底按底色亮度取反——写死白底黑字到黑底页就是黑底黑字。 */
    private fun flowStyle(bg: String, ctx: Ctx): String {
        val v = Regex("#([0-9A-Fa-f]{6})").find(bg)?.groupValues?.get(1)?.toInt(16) ?: 0xFFFFFF
        val lum = (0.299 * ((v shr 16) and 0xFF) + 0.587 * ((v shr 8) and 0xFF) + 0.114 * (v and 0xFF)) / 255.0
        val veil = if (lum > 0.45) "rgba(255,255,255,.82)" else "rgba(0,0,0,.82)"
        return "color:" + hex(textColor(ctx)) + ";background:" + veil
    }

    /** 缺省字色取本页配色表的 textAndLines（第 2 色），没表就黑。 */
    private fun textColor(ctx: Ctx): Int {
        val fg = ctx.pal.getOrNull(1) ?: 0x000000
        // 配色表 tx1 和本页底色分不开时（实测 37625 页 17 的图表标签：tx1=白、底色也白），
        // 换成黑/白里对比更大的那档——不然字等于没画。只改「没写字色」的默认值，有色的不动。
        if (kotlin.math.abs(lum(fg) - lum(ctx.pageBg)) >= 0.25) return fg
        return if (lum(ctx.pageBg) > 0.5) 0x000000 else 0xFFFFFF
    }

    /** 一个形状里所有文本块；自动编号按块内连续项自增（跨块不重算，PowerPoint 也是这么显示段内序号的）。 */
    private fun blockHtml(blocks: List<PptBinary.StyledBlock>, ctx: Ctx, k: Double): String {
        val sb = StringBuilder()
        var num = 0
        for (blk in blocks) {
            for (para in blk.paras) {
                val auto = para.para.bulletChar and 0x00010000 != 0
                num = if (auto) num + 1 else 0
                sb.append(paraHtml(para, ctx, k, num, blk.role != 0))
            }
        }
        return sb.toString()
    }

    private fun paraHtml(para: PptBinary.StyledPara, ctx: Ctx, k: Double, num: Int, body: Boolean): String {
        val p = para.para
        val st = StringBuilder("margin:0")
        val before = spacePoints(p.spaceBeforeRaw)
        val after = spacePoints(p.spaceAfterRaw)
        if (before != null) st.append(";margin-top:").append(px(before, k))
        if (after != null) st.append(";margin-bottom:").append(px(after, k))
        val align = when (p.align) { 1 -> "center"; 2 -> "right"; 3, 4 -> "justify"; else -> null }
        if (align != null) st.append(";text-align:").append(align)
        // 缩进按 LibreOffice `ImplGetNumberFormat` 的口径：正文左边取 textOffset/bulletOffset 的较大值，
        // 首行往回让到较小值那一边（符号就落在那儿）。旧写法 `-leftUnits` 恒为负，缩进一条都没生效过。
        val textOfs = indentPoints(p.leftUnits)
        val buOfs = indentPoints(p.hangingUnits)
        val abs = maxOf(textOfs, buOfs)
        if (abs > 0.0) st.append(";padding-left:").append(px(abs, k))
            .append(";text-indent:-").append(px(abs - minOf(textOfs, buOfs), k))
        // 行高是百分比，CSS 按**元素自己的字号**算：字号只写在里面的 span 上时 `.pz` 退回默认 16px，
        // 90% 就是 14.4px 的行框装 35px 的字——真机截图里正文行行互相压，就是这个。段里取最大字号
        // 写在段上，行框才和 PowerPoint 一样按本段最高的字算。
        para.pieces.maxOfOrNull { if (it.sizePt > 0) it.sizePt.toDouble() else 18.0 }?.let {
            st.append(";font-size:").append(px(it, k))
        }
        lineHeight(p)?.let { st.append(";line-height:").append(it) }
        val content = StringBuilder()
        PptTextLayout.bullet(p, ctx.fonts, body, num)?.let {
            // 符号自己占住「bulletOffset → textOffset」这段宽，正文才正好从 textOffset 起。
            val gap = (textOfs - buOfs).coerceAtLeast(0.0)
            content.append("<span style=\"display:inline-block;width:")
                .append(px(if (gap >= 4.0) gap else gap + 6.0, k))
                .append(";text-indent:0\">").append(esc(it)).append("</span>")
        }
        for (piece in para.pieces) content.append(pieceHtml(piece, ctx, k))
        if (content.isEmpty()) content.append("&nbsp;")
        return StringBuilder("<div class=\"pz\" style=\"").append(st).append("\">").append(content)
            .append("</div>").toString()
    }

    /** 段落缩进：原始值是 1/8 磅的**有符号** 16 位（u16 读回来 0xFFFFxx 就是负数），负数按 0 处理。 */
    private fun indentPoints(raw: Int): Double {
        if (raw < 0) return 0.0
        val v = if (raw > 0x7FFF) raw - 0x10000 else raw
        return if (v <= 0) 0.0 else PptBinary.toPoints(v)
    }

    /**
     * 项目符号：自动编号出本块内自增的序号；符号字体（Wingdings/Symbol 那几套）按码点表翻成
     * 通用 Unicode——安卓没装这些字库，直接输出原码点就是一行 `w`、`n`，正是「解析出来看不懂」的来源。
     */
    private fun bulletOf(p: PptBinary.EffPara, num: Int, ctx: Ctx): String? {
        if (!p.bulleted) return null
        val c = p.bulletChar
        if (c and 0xFFFF == 0) return null
        if (c and 0x00010000 != 0) return if (num > 0) "$num." else null
        if (c < 0 || c and 0xFFFF == 0xFFFF) return "•"
        val ch = c and 0xFFFF
        // 没写 buFont 时项目符号字体默认取字体表第 0 项（[MS-PPT] 2.6.3，实测 2cade…ppt 的
        // font[0]=Wingdings，缺这层回退就把符号码位原样画成字母 l）。
        symbolGlyph(ctx.fonts.getOrNull(p.bulletFont) ?: ctx.fonts.firstOrNull(), ch)?.let { return it }
        return runCatching { String(Character.toChars(ch)) }.getOrNull() ?: "•"
    }

    /** 符号字体码点 → Unicode。表只收常见的项目符号/勾叉，认不出返回 null 由调用方退回圆点。 */
    private fun symbolGlyph(fontName: String?, ch: Int): String? {
        val name = fontName?.trim()?.lowercase() ?: return null
        val symbol = name.contains("wingdings") || name.contains("webdings") ||
            name == "symbol" || name == "marlett" || name.contains("symbol ")
        if (!symbol) return null
        val table = when {
            name == "symbol" -> SYMBOL_GLYPHS
            name.contains("webdings") -> WEBDINGS_GLYPHS
            else -> WINGDINGS_GLYPHS
        }
        return table[ch]
    }

    private val WINGDINGS_GLYPHS = mapOf(
        0x6C to "●", 0x6D to "●", 0x6E to "■", 0x6F to "□", 0x70 to "□", 0x71 to "❑",
        0x72 to "❒", 0x73 to "⬧", 0x74 to "⧫", 0x75 to "◆", 0x76 to "❖", 0x77 to "⬥",
        0xA0 to "▪", 0xA1 to "⚪", 0xA8 to "✓", 0xF8 to "✗", 0xFD to "☐", 0xFE to "☑"
    )
    private val WEBDINGS_GLYPHS = mapOf(
        0x6E to "▶", 0x6F to "▶", 0x70 to "▶", 0x71 to "▶", 0x74 to "♦", 0xA0 to "•"
    )
    private val SYMBOL_GLYPHS = mapOf(
        0xB7 to "•", 0x6C to "●", 0x6D to "○", 0x6E to "■", 0x6F to "□", 0x70 to "◆", 0x71 to "◇"
    )

    private fun spacePoints(raw: Int): Double? {
        if (raw < 0) return null
        if (raw and 0xF != 0) return null                 // 百分比间距不折算，按段落缺省
        val pts = (raw ushr 4) and 0xFFFFFFF
        return if (pts in 1..600) pts.toDouble() else null
    }

    /**
     * 行距按百分比出：10 个样本里出现过的原始值全在 50~120（83/87/80/100/70/90/50/110/93/120/60/117），
     * 没有一个是磅——按磅排会把 18 磅字撑到 100 磅行高，字被形状裁掉。
     */
    /**
     * 行高。`P_LINE_SPACING` 存的是「单倍行距的百分比」，不是「字号的百分比」——PowerPoint 的单倍
     * 行距本身约 1.2 倍字高。直接写 `100%` 会让 50px 的字只分到 50px 行框，下行部（p/g/y 的尾巴）
     * 被 `overflow:hidden` 切掉（真机截图里 "Vehicle Ownership" 的 p 就是缺下半截）。所以按 115% 兜底。
     */
    private fun lineHeight(p: PptBinary.EffPara): String? {
        val v = if (p.lineSpacingValue > 0) p.lineSpacingValue else return null
        return if (v in 10..600) "${maxOf(v, 115)}%" else null
    }

    /** 一片字：字号/粗细/斜体/下划线/颜色/字体，上下标换 70% 的 sup/sub。 */
    private fun pieceHtml(piece: PptBinary.EffPiece, ctx: Ctx, k: Double): String {
        val text = esc(piece.text)
        if (text.isEmpty()) return ""
        val st = StringBuilder()
        st.append("font-size:").append(px(if (piece.sizePt > 0) piece.sizePt.toDouble() else 18.0, k))
        if (piece.bold) st.append(";font-weight:bold")
        if (piece.italic) st.append(";font-style:italic")
        val deco = ArrayList<String>()
        if (piece.underline) deco.add("underline")
        if (piece.strikethrough) deco.add("line-through")
        if (deco.isNotEmpty()) st.append(";text-decoration:").append(deco.joinToString(" "))
        if (piece.shadow) st.append(";text-shadow:1px 1px 2px rgba(0,0,0,.55)")
        readable(colorOf(piece.color, ctx), ctx)?.let { st.append(";color:").append(hex(it)) }
        fontOf(piece)?.let { st.append(";font-family:").append(it) }
        val tag = when {
            piece.superscript > 0 -> "sup"
            piece.superscript < 0 -> "sub"
            else -> "span"
        }
        if (tag != "span") st.append(";font-size:70%")
        return StringBuilder("<").append(tag).append(" style=\"").append(st).append("\">")
            .append(text).append("</").append(tag).append(">").toString()
    }

    /** 字体名要过滤掉引号括号之类，免得把 style 属性截断；补一份中英文后备。 */
    private fun fontOf(piece: PptBinary.EffPiece): String? {
        val name = piece.fontName?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: return null
        val safe = buildString {
            for (c in name) {
                if (c.isLetterOrDigit() || c == ' ' || c == '-' || c == '.' || c.code > 0x2E80) append(c)
            }
        }.trim()
        if (safe.isEmpty()) return null
        return "'$safe','Noto Sans CJK SC','Microsoft YaHei',sans-serif"
    }

    /** 磅 → CSS 像素（带单位）：[k] 是本页的缩放系数（1 磅折几像素）。 */
    private fun px(pt: Double, k: Double): String = num(pt * k) + "px"

    private fun num(v: Double): String {
        val r = Math.round(v * 100.0) / 100.0
        return if (r == Math.floor(r) && !r.isInfinite()) r.toLong().toString() else r.toString()
    }

    private fun hex(c: Int): String = "#%06X".format(c and 0xFFFFFF)

    /** 转义 HTML 特殊字符；软换行（0x0B）和回车转成 `<br>`，其余控制字符丢掉。 */
    private fun esc(s: String): String = buildString(s.length + 8) {
        for (c in s) {
            when {
                c == '<' -> append("&lt;")
                c == '>' -> append("&gt;")
                c == '&' -> append("&amp;")
                c == '"' -> append("&quot;")
                c == '\n' || c.code == 11 || c == '\r' -> append("<br>")
                c.code == 9 -> append("&emsp;")
                c.code < 32 -> {}
                else -> append(c)
            }
        }
    }

    /** 只比「字在不在」用：抹掉所有空白，免得源文件里的连续空格造成假缺失。 */
    private fun norm(s: String): String = buildString(s.length) {
        for (c in s) if (!c.isWhitespace()) append(c)
    }
}
