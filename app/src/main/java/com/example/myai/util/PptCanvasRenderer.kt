package com.example.myai.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import java.util.Collections

/**
 * .ppt 原生 Canvas 直渲：复用 PptBinary 已经解好的形状/文字/图片，不再生成 HTML、不跑 html2canvas。
 * 复杂 EMF/WMF/OLE 页返回 unsupported，由上层决定是否回退 WebView；常见文字/形状/位图页走原生。
 */
object PptCanvasRenderer {

    data class Result(
        val pages: Map<Int, ByteArray>,
        val unsupported: Map<Int, String>
    )

    private data class TextBox(val width: Int, val height: Int, val align: Layout.Alignment)

    private val BG_PROPS = intArrayOf(PptBinary.P_FILL_HITTEST, PptBinary.P_FILL_TYPE, PptBinary.P_FILL_COLOR, PptBinary.P_FILL_BACK_COLOR)

    fun render(ppt: PptBinary, codepage: Int, maxPages: Int, longEdge: Int = 1802): Result {
        val pages = ppt.pages(codepage).take(maxPages)
        val fonts = ppt.fonts()
        val rootMaster = ppt.all(PptBinary.MAIN_MASTER).firstOrNull()
        val size = ppt.pageSize()
        val wPt = PptBinary.toPoints(size[0]).coerceAtLeast(1.0)
        val hPt = PptBinary.toPoints(size[1]).coerceAtLeast(1.0)
        val k = longEdge / maxOf(wPt, hPt)
        val out = LinkedHashMap<Int, ByteArray>()
        val bad = LinkedHashMap<Int, String>()

        for (pg in pages) {
            val master = runCatching { ppt.masterOf(pg) }.getOrNull() ?: rootMaster
            val pal = runCatching { ppt.paletteFor(pg, master) }.getOrDefault(ppt.palette())
            val slideShapes = runCatching { ppt.escherShapes(pg.container) }.getOrDefault(emptyList())
            val masterShapes = runCatching { ppt.escherShapes(master) }.getOrDefault(emptyList())
            val bmp = Bitmap.createBitmap((wPt * k).toInt().coerceAtLeast(1), (hPt * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.scale(k.toFloat(), k.toFloat())
            val reason = renderPage(c, ppt, pg, master, pal, slideShapes, masterShapes, fonts, wPt, hPt, codepage)
            if (reason != null) {
                bmp.recycle()
                bad[pg.no - 1] = reason
            } else {
                val jpg = java.io.ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, jpg)
                out[pg.no - 1] = jpg.toByteArray()
                bmp.recycle()
            }
        }
        return Result(Collections.unmodifiableMap(out), Collections.unmodifiableMap(bad))
    }

    /** `TextFooterAtom`(4026)：日期与页脚的正文存在文档流里，母版占位符形状自己是空字。 */
    private val FOOTER_ATOM = 0x0FBA

    /** 判断一条页脚候选文字是不是日期：含 19xx/20xx 四位年份。 */
    private val YEAR_RE = Regex("(19|20)\\d{2}")

    /**
     * 页脚要显示的两段字。母版占位符形状自带的是自动占位符 `*`，真正的日期与页脚写在文档流的
     * 名字/文本原子里（实测类型 0x0FBA、UTF-16）；同一类原子还混着 MathType/图表的对象名
     * （`Equation`、`Equation.DSMT4`、`MSGraph.Chart.8` 这些都带点号），先剔掉；剩下带年份的那条
     * 当日期（实测 `26 August 2004`），另一条当页脚（`Transport CDM Workshop`），逐页相同——
     * 与 WPS 每页显示同一组页脚一致。
     */
    internal fun footerPair(ppt: PptBinary, cp: Int): Pair<String, String> {
        val kept = ArrayList<String>()
        for (r in ppt.all(FOOTER_ATOM)) {
            val s = runCatching { String(ppt.payloadBytes(r), Charsets.UTF_16LE) }
                .getOrDefault("").replace("\u0000", "").trim()
            if (s.isEmpty() || s == "*" || kept.contains(s)) continue
            if (s.contains(".") || s.startsWith("_") || s.contains("PPT") ||
                s.contains("Equation") || s.contains("MathType") ||
                s.contains("Chart") || s.contains("MSGraph") || s.contains("Word") ||
                s.contains("Excel")) continue
            kept.add(s)
        }
        val date = kept.firstOrNull { YEAR_RE.containsMatchIn(it) } ?: ""
        return Pair(date, kept.firstOrNull { it != date } ?: "")
    }

    /** 页脚一行字：按框高定字号、放不下就收，基线居中。 */
    private fun footerLine(c: Canvas, l: Float, t: Float, w: Float, h: Float, s: String, right: Boolean) {
        if (s.isEmpty() || w <= 1f || h <= 1f) return
        val p = Paint()
        p.isAntiAlias = true
        p.color = Color.BLACK
        var size = h * 0.72f
        if (size > 16f) size = 16f
        if (size < 5f) size = 5f
        p.textSize = size
        while (size > 5f && p.measureText(s) > w) { size *= 0.94f; p.textSize = size }
        val fm = p.fontMetrics
        val x = if (right) l + w - p.measureText(s) else l
        c.drawText(s, x, t + h / 2f - (fm.ascent + fm.descent) / 2f, p)
    }

    private fun renderPage(
        c: Canvas, ppt: PptBinary, pg: PptBinary.PageInfo, master: PptBinary.Rec?, pal: IntArray,
        slideShapes: List<PptBinary.EscherShape>, masterShapes: List<PptBinary.EscherShape>,
        fonts: List<String>, wPt: Double, hPt: Double, codepage: Int
    ): String? {
        val bg = slideShapes.firstOrNull { it.flags and PptBinary.SP_BACKGROUND != 0 && !it.isDeleted }
        val masterBg = masterShapes.firstOrNull { it.flags and PptBinary.SP_BACKGROUND != 0 && !it.isDeleted }
        val sameAsMaster = bg != null && masterBg != null && BG_PROPS.all { bg.prop(it) == masterBg.prop(it) }
        val bgRef = bg?.colorOf(PptBinary.P_FILL_COLOR)
        val bgColor = when {
            bg == null -> pal.getOrNull(0) ?: Color.WHITE
            bgRef == null -> Color.WHITE
            bgRef.indexed && bgRef.index == 0 -> Color.WHITE
            sameAsMaster -> Color.WHITE
            else -> ppt.colorOf(bgRef, pal) ?: Color.WHITE
        }
        val pageBg = opaque(bgColor)
        c.drawColor(pageBg)

        // 母版装饰（非占位符）：还要再分两层——方格纸那种「纯线段」（一个方向铺满、另一个方向
        // 厚度为 0、不填不贴图）是背景的背景，排在最底；其余母版装饰在其上。
        val spare = ArrayList(pg.textBlocks)
        val deco = ArrayList<PptBinary.EscherShape>()
        val under = ArrayList<PptBinary.EscherShape>()
        val footSlots = ArrayList<PptBinary.EscherShape>()
        for (sp in masterShapes) {
            if (sp.isDeleted || sp.isGroup) continue
            // 母版占位符里只有标题/正文的内容由幻灯片自己给（本机已画），日期/页脚/页码三格
            // 只有母版有——之前把它们连着一起跳过，WPS 每页都有的页脚在本机整个消失。
            if (sp.phType >= 0) {
                // 母版占位符一律不走装饰绘制：标题/正文内容由幻灯片自己给，日期/页脚/页码三格
                // 形状自带的文字是 PowerPoint 的自动占位符（实测就是一个个 `*`，画出来满屏星号），
                // 这里只借它们的框位，真正的日期/页脚文字从文档流里取，页码用页号。
                if (sp.phType in 2..4) footSlots.add(sp)
                continue
            }
            if (sp.flags and PptBinary.SP_BACKGROUND != 0) continue
            val pureLine = (sp.widthUnits <= 0 || sp.heightUnits <= 0) &&
                !isFilled(sp) && sp.fillBlipIndexes().isEmpty()
            (if (pureLine) under else deco).add(sp)
        }
        for (sp in under) drawShape(c, ppt, sp, master, pal, pageBg, fonts, codepage)
        for (sp in deco) drawShape(c, ppt, sp, master, pal, pageBg, fonts, codepage)
        // 页脚三件套与母版上那个 teri 标志同层：在方格纸横线竖线之上、背景照片之下。
        // 所以第 1/3 页那种整页照片会把日期/页脚/页码一起盖掉（与 WPS 一致），
        // 之前把它排在背景图之后，照片页凭空多出一行页脚，是错层。
        if (footSlots.isNotEmpty()) {
            val pair = footerPair(ppt, codepage)
            for (sp in footSlots) {
                val bb = sp.boundsUnits()
                val l = PptBinary.toPoints(bb[0]).toFloat(); val t = PptBinary.toPoints(bb[1]).toFloat()
                val rr = PptBinary.toPoints(bb[2]).toFloat(); val bt = PptBinary.toPoints(bb[3]).toFloat()
                val s = when (sp.phType) { 2 -> pair.first; 3 -> pair.second; else -> pg.no.toString() }
                footerLine(c, l, t, rr - l, bt - t, s, sp.phType == 4)
            }
        }
        // 幻灯片自己的背景图（实测第 1/3 页那张整页照片）要盖在**上面这几层母版内容之上**：
        // WPS 里那两页看不到网格、也看不到母版装饰和页脚，只有照片和正文——照片先画、网格后画
        // 就变成网格浮在照片上（用户指出的错层）。
        val bgPic = pictureOf(ppt, bg)
        if (bgPic != null) {
            val b = decodeBitmap(bgPic)
            if (b == null) return "母版底图是不支持的图元格式"
            c.drawBitmap(b, null, RectF(0f, 0f, wPt.toFloat(), hPt.toFloat()), null)
            b.recycle()
        }
        // 表格只补网格线。格子带填充的说明它是被误判成表格的示意图（实测 p6 的三行气泡），
        // 这种连网格线都不画，交给各形状自己按填充/字色画。
        val table = PptTableLayout.detect(ppt, slideShapes, codepage, master, fonts)
        val plainCells = table?.rows?.flatten()?.none { isFilled(it.shape) } ?: false
        if (table != null && plainCells) drawTable(c, ppt, table, pal, fonts, pageBg)
        val peerList = ArrayList<Peer>()
        for (sp in slideShapes) {
            if (sp.isDeleted || sp.isGroup) continue
            val bb = sp.boundsUnits()
            val l = PptBinary.toPoints(bb[0]).toFloat(); val t = PptBinary.toPoints(bb[1]).toFloat()
            val r = PptBinary.toPoints(bb[2]).toFloat(); val b = PptBinary.toPoints(bb[3]).toFloat()
            // 容器判定：带图元预览、且明显小于整页（铺满整页的是底图，不能当图表容器）。
            val pic = (r - l) * (b - t) < 0.7f * wPt.toFloat() * hPt.toFloat() &&
                sp.fillBlipIndexes().any { i -> runCatching { ppt.pictureOf(i) }.getOrNull() != null }
            peerList.add(Peer(sp.id, l, t, r, b, isFilled(sp), pic))
        }
        for (sp in slideShapes) {
            if (sp.isDeleted || sp.isGroup) continue
            if (sp.flags and PptBinary.SP_BACKGROUND != 0) continue
            var blocks = runCatching { ppt.styledShape(sp.rec, codepage, master, fonts) }.getOrDefault(emptyList())
            if (blocks.none { it.text.isNotEmpty() } && sp.phType >= 0) {
                val at = spare.indexOfFirst { b -> if (sp.phType == 0) b.role == 0 else b.role != 0 }
                if (at >= 0) {
                    val b = spare.removeAt(at)
                    val styleRole = if (sp.phType == 0) 0 else 1
                    val paras = runCatching { ppt.slwtParas(b, codepage, master, fonts, styleRole) }.getOrDefault(emptyList())
                    if (paras.isNotEmpty()) blocks = listOf(PptBinary.StyledBlock(styleRole, paras, true))
                }
            }
            val reason = drawShape(c, ppt, sp, master, pal, pageBg, fonts, codepage, blocks, peerList)
            if (reason != null) {
                val b = sp.boundsUnits()
                val area = kotlin.math.abs((b[2] - b[0]).toLong() * (b[3] - b[1]).toLong()).toDouble()
                val pageArea = wPt.toDouble() * 8 * hPt.toDouble() * 8
                // 小型图元/嵌入对象当装饰跳过；大面积图表仍标记回退，避免静默丢内容。
                if (area > pageArea * 0.15 || sp.flags and PptBinary.SP_OLE != 0) return reason
            }
        }
        return null
    }

    /**
     * 只补格子线。**不再铺白底、也不再把格子里的字重排**：那样会把示意图（SmartArt/气泡图）
     * 的填充色和形状整个吃掉——实测 p6 的三行气泡因此变成一张白表格。
     * 文字仍由各自的形状按自己的填充/字色画，表格只多出那几条网格线。
     */
    private fun drawTable(c: Canvas, ppt: PptBinary, table: PptTableLayout.Table, pal: IntArray, fonts: List<String>, pageBg: Int) {
        val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = readableColor(0xFF7F7F7F.toInt(), pal, pageBg)
            style = Paint.Style.STROKE
            strokeWidth = 0.75f
        }
        for (x in table.xLines) c.drawLine(x.toFloat(), table.top.toFloat(), x.toFloat(), table.bottom.toFloat(), grid)
        for (y in table.yLines) c.drawLine(table.left.toFloat(), y.toFloat(), table.right.toFloat(), y.toFloat(), grid)
    }

    private fun drawShape(
        c: Canvas, ppt: PptBinary, sp: PptBinary.EscherShape, master: PptBinary.Rec?,
        pal: IntArray, pageBg: Int, fonts: List<String>, codepage: Int,
        blocks: List<PptBinary.StyledBlock>? = null,
        peers: List<Peer> = emptyList()
    ): String? {
        val b = sp.boundsUnits()
        val rect = RectF(
            PptBinary.toPoints(b[0]).toFloat(), PptBinary.toPoints(b[1]).toFloat(),
            PptBinary.toPoints(b[2]).toFloat(), PptBinary.toPoints(b[3]).toFloat()
        )
        val w = rect.width(); val h = rect.height()
        if (w <= 0 && h <= 0 && !sp.complex.containsKey(PptBinary.P_GEOM_VERTICES)) return null

        val pic = pictureOf(ppt, sp)
        // 填充色提到外层算：文字对比兜底要拿它当底，不能只看页面底色。
        val fill = if (pic == null && sp.flags and PptBinary.SP_OLE == 0 && isFilled(sp))
            ppt.colorOf(sp.colorOf(PptBinary.P_FILL_COLOR), pal)?.let(::opaque) else null
        if (pic != null) {
            val bmp = decodeBitmap(pic)
            if (bmp != null) {
                c.drawBitmap(bmp, null, rect, null)
                bmp.recycle()
            } else if (!drawVector(c, pic, rect, pageBg, pal)) return "图元 type=${pic.type.toString(16)} size=${pic.bytes.size} SVG失败: $lastVectorError"
        } else if (sp.flags and PptBinary.SP_OLE != 0) {
            return "嵌入对象(${sp.name()})原生快通道暂不画"
        } else {
            // LineStyle(0x01C4) 的 1/2/3/4 分别是实线/细线/粗线/双线，都属于「要画」；
            // 「不描边」本来就用「没写线色」表达（文本框就是这么默认无线的）。
            // 之前这里写的是 `LineStyle==1 → 无线`，正好把最常见的实线判成不画，
            // 母版方格纸那六十多条横线因此整片消失（实测 t.ppt 每页背景）。
            val label = isPictureLabel(
                rect.left.toDouble(), rect.top.toDouble(), rect.right.toDouble(), rect.bottom.toDouble(), sp, peers
            )
            val lineColor = if (label) null else ppt.colorOf(sp.colorOf(PptBinary.P_LINE_COLOR), pal)?.let(::opaque)
            val lw = (sp.prop(PptBinary.P_LINE_WIDTH)?.toDouble() ?: 12700.0).coerceAtLeast(0.4) / 12700.0
            // 连接线：文件里没有 CnxAtom、也没有翻转位（整份 0x0400 都缺），方向只能按「哪条对角线的两端
            // 更贴近别的形状的边框」推——实测 customGeo p17 三条线这样推出来和 WPS 一致。
            // 之前它落到下面的 drawRect 分支，p17 的三条箭头就变成了三个空心方框。
            if (sp.hasProp(PptBinary.P_CONNECTOR_STYLE)) {
                if (lineColor != null) {
                    val e = connectorEnds(sp.id, rect.left, rect.top, rect.right, rect.bottom, peers)
                    c.drawLine(e[0], e[1], e[2], e[3], Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = lineColor; style = Paint.Style.STROKE; strokeWidth = lw.toFloat()
                    })
                    val size = maxOf(6f, (lw * 4).toFloat())
                    if ((sp.prop(PptBinary.P_LINE_START_ARROW) ?: 0) != 0) arrow(c, e[0], e[1], e[2], e[3], lineColor, size)
                    if ((sp.prop(PptBinary.P_LINE_END_ARROW) ?: 0) != 0) arrow(c, e[2], e[3], e[0], e[1], lineColor, size)
                }
            } else {
            val path = geometryPath(sp, rect)
            if (path != null) {
                if (fill != null) c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill; style = Paint.Style.FILL })
                if (lineColor != null) c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = lineColor; style = Paint.Style.STROKE; strokeWidth = lw.toFloat() })
            } else if (w > 0 && h > 0) {
                if (fill != null) c.drawRect(rect, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill; style = Paint.Style.FILL })
                if (lineColor != null) c.drawRect(rect, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = lineColor; style = Paint.Style.STROKE; strokeWidth = lw.toFloat() })
            } else if (lineColor != null) {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = lineColor; strokeWidth = lw.toFloat() }
                c.drawLine(rect.left, rect.top, rect.right, rect.bottom, p)
                drawArrows(c, sp, rect, lineColor, lw.toFloat())
            }
            }
        }

        val textBlocks = blocks ?: runCatching { ppt.styledShape(sp.rec, codepage, master, fonts) }.getOrDefault(emptyList())
        if (textBlocks.isNotEmpty()) drawText(c, ppt, sp, textBlocks, rect, pal, fonts, pageBg,
            textBg = fill ?: pageBg)
        return null
    }

    private fun phOfRole(role: Int): Int = when (role) {
        0 -> 0
        1, 2, 5 -> 1
        3 -> 2
        4 -> 3
        6 -> 0
        else -> role
    }

    private fun isFilled(sp: PptBinary.EscherShape): Boolean =
        sp.prop(PptBinary.P_FILL_HITTEST)?.let { it and 0x10 != 0 } ?: sp.hasProp(PptBinary.P_FILL_COLOR)

    /** 自定义顶点/段码 → Path；坐标按几何空间映射到形状外框。 */
    private fun geometryPath(sp: PptBinary.EscherShape, r: RectF): Path? {
        val geom = sp.prop(0x380) ?: 0
        if (!sp.complex.containsKey(PptBinary.P_GEOM_VERTICES)) {
            // 标注气泡（callout）：这份文件里形状类型既不在 ShapeAtom 也不在 0x0144，只能靠
            // 形状名 + adj1/adj2 认（实测 customGeo p6/p36 全是这样）。
            calloutPath(sp, r)?.let { return it }
            return when (geom) {
                1 -> Path().apply { addRoundRect(r, minOf(r.width(), r.height()) * 0.16f, minOf(r.width(), r.height()) * 0.16f, Path.Direction.CW) }
                2 -> Path().apply { addOval(r, Path.Direction.CW) }
                12 -> cylinderPath(r)
                22 -> {
                    val cut = minOf(r.width(), r.height()) * 0.22f
                    Path().apply {
                        moveTo(r.left, r.top); lineTo(r.right - cut, r.top); lineTo(r.right, r.top + cut)
                        lineTo(r.right, r.bottom - cut); lineTo(r.right - cut, r.bottom); lineTo(r.left, r.bottom); close()
                    }
                }
                else -> null
            }
        }
        val vb = sp.complex[PptBinary.P_GEOM_VERTICES] ?: return null
        val vw = (sp.prop(PptBinary.P_GEOM_RIGHT) ?: 0).toDouble()
        val vh = (sp.prop(PptBinary.P_GEOM_BOTTOM) ?: 0).toDouble()
        if (vw <= 0 || vh <= 0) return null
        // pVertices 实测是「6 字节头 + (i32 x, i32 y) …」：按 u16 对读会把一个坐标劈成两半，
        // 拼出来的点全是噪声（这就是 p33/p4 饼图一直解不出的原因）。按 32 位读、用路径空间归一化后
        // 落在 [-0.6,1.6] 才算成立；不成立再退回 u16 对的老读法。
        fun le32(b: ByteArray, k: Int) = (b[k].toInt() and 0xFF) or ((b[k + 1].toInt() and 0xFF) shl 8) or
            ((b[k + 2].toInt() and 0xFF) shl 16) or ((b[k + 3].toInt() and 0xFF) shl 24)
        fun le16(b: ByteArray, k: Int) = ((b[k].toInt() and 0xFF) or ((b[k + 1].toInt() and 0xFF) shl 8)).toShort()
        val pts = ArrayList<Pair<Double, Double>>()
        val h = if (vb.size >= 6) 6 else 0
        var k = h
        while (k + 7 < vb.size) {
            pts.add(le32(vb, k) / vw to le32(vb, k + 4) / vh); k += 8
        }
        if (pts.isEmpty() || pts.any { it.first < -0.6 || it.first > 1.6 || it.second < -0.6 || it.second > 1.6 }) {
            pts.clear()
            var i = h
            while (i + 3 < vb.size) {
                pts.add(le16(vb, i).toDouble() / vw to le16(vb, i + 2).toDouble() / vh); i += 4
            }
        }
        if (pts.size < 3) return null
        // 顶点是文件对圆弧的折线近似（实测饼图：7 个折点 + 圆心 + 首点重复闭合）。
        // 认出「扇形」这个结构就改画真弧：某个顶点到其余连续各点的距离基本等距，
        // 且首尾同点闭合——认不出就照旧连折线，别的形状（圆角矩形等）一点不动。
        sectorOf(pts)?.let { (center, arc) ->
            val path = Path()
            val cx = r.left + (center.first * r.width()).toFloat()
            val cy = r.top + (center.second * r.height()).toFloat()
            path.moveTo(cx, cy)
            val rad = arc.map { kotlin.math.hypot(it.first - center.first, it.second - center.second) }.average()
            val rx = (rad * r.width()).toFloat()
            val ry = (rad * r.height()).toFloat()
            val oval = RectF(cx - rx, cy - ry, cx + rx, cy + ry)
            val ang = arc.map { Math.toDegrees(kotlin.math.atan2(it.second - center.second, it.first - center.first)) }
            var sweep = 0.0
            for (i in 1 until ang.size) {
                var d = ang[i] - ang[i - 1]
                while (d > 180.0) d -= 360.0
                while (d < -180.0) d += 360.0
                sweep += d
            }
            path.arcTo(oval, ang.first().toFloat(), sweep.toFloat(), false)
            path.close()
            return path
        }
        val path = Path()
        pts.forEachIndexed { idx, p ->
            val x = r.left + (p.first * r.width()).toFloat()
            val y = r.top + (p.second * r.height()).toFloat()
            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        return path
    }

    /**
     * 标注气泡 = 主体 + 楔形尖角。这份文件里形状类型既不在 PPT 层 ShapeAtom（整份只有一个、且是垃圾值），
     * 也不在 Escher 0x0144（那个字段按 [MS-ODRAW] 只有 0..4，是「直线/多边形/曲线」这类路径种类），
     * 所以主体形状只能按形状内部名认（PowerPoint/WPS 存英文「Rounded Rectangular Callout」，中文版存「标注」）。
     * 尖端位置用 adj1/adj2（0x0147/0x0148）：Escher 里的相对量一律是 16.16 定点，即 1/65536、相对主体中心。
     */
    private fun calloutPath(sp: PptBinary.EscherShape, r: RectF): Path? {
        val a1 = sp.prop(PptBinary.P_GEOM_ADJUST) ?: return null
        val a2 = sp.prop(PptBinary.P_GEOM_ADJUST2) ?: return null
        val nm = sp.name()
        if (!(nm.contains("Callout", true) || nm.contains("标注"))) return null
        val w = r.width().toDouble(); val h = r.height().toDouble()
        if (w <= 0 || h <= 0) return null
        val ellipse = nm.contains("llipse", true) || nm.contains("椭圆")
        val body = Path()
        val rect = RectF(r.left, r.top, r.right, r.bottom)
        when {
            ellipse -> body.addOval(rect, Path.Direction.CW)
            nm.contains("ound", true) -> {
                val rr = (minOf(w, h) * 0.16667).toFloat()   // OOXML wedgeRoundRectCallout 的 adj3 默认值
                body.addRoundRect(rect, rr, rr, Path.Direction.CW)
            }
            else -> body.addRect(rect, Path.Direction.CW)
        }
        // adj 折算出的尖角要么在框内、要么浅到看不见（实测 customGeo 的 0x0147/0x0148 和 WPS 画的方向
        // 连 x 的符号都对不上，5 个里 3 个反号），这两种情况都当它不可信，退回 OOXML wedgeRoundRectCallout
        // 的默认尖端（左下方），保证每个气泡都有 WPS 那样又长又细的尖头。
        val adjTail = calloutTail(w, h, a1 / 65536.0, a2 / 65536.0)
        val t = if (adjTail != null && tailDepth(adjTail, w, h) >= minOf(w, h) * 0.2) adjTail
            else calloutTail(w, h, DEFAULT_CALLOUT_ADJ1, DEFAULT_CALLOUT_ADJ2) ?: return body
        val out = Path()
        out.addPath(body)
        out.moveTo((r.left + t[0]).toFloat(), (r.top + t[1]).toFloat())
        out.lineTo((r.left + t[2]).toFloat(), (r.top + t[3]).toFloat())
        out.lineTo((r.left + t[4]).toFloat(), (r.top + t[5]).toFloat())
        out.close()
        return out
    }

    /**
     * 楔形标注的尖角，照 ECMA-376 `presetShapeDefinitions.xml` 的 wedgeRectCallout/wedgeRoundRectCallout 抄：
     * 尖端 = 中心 + (adj1·w, adj2·h)；底边是「尖端那一侧」那条边上固定的 3/12 宽区间
     * （`x1 = w·(dxPos>0?7:2)/12`、`x2 = w·(dxPos>0?10:5)/12`）；走横边还是竖边按 OOXML 的
     * `dz = |dyPos| - |dxPos·h/w|` 判。返回 (底边1 x, y, 底边2 x, y, 尖端 x, y)，坐标相对主体左上角。
     * 尖端落在主体内部时返回 null（原式这时会在框边上刻出一道 V 形缺口，那是退化数据，调用方改走默认尖端）。
     */
    internal fun calloutTail(w: Double, h: Double, adj1: Double, adj2: Double): DoubleArray? {
        if (w <= 0 || h <= 0) return null
        val dxPos = w * adj1
        val dyPos = h * adj2
        val apexX = w / 2 + dxPos
        val apexY = h / 2 + dyPos
        if (kotlin.math.abs(dxPos) <= w / 2 && kotlin.math.abs(dyPos) <= h / 2) return null
        val dz = kotlin.math.abs(dyPos) - kotlin.math.abs(dxPos * h / w)
        val x1 = w * (if (dxPos > 0) 7 else 2) / 12
        val x2 = w * (if (dxPos > 0) 10 else 5) / 12
        val y1 = h * (if (dyPos > 0) 7 else 2) / 12
        val y2 = h * (if (dyPos > 0) 10 else 5) / 12
        return when {
            dz > 0 && dyPos > 0 -> doubleArrayOf(x1, h, x2, h, apexX, apexY)
            dz > 0 -> doubleArrayOf(x1, 0.0, x2, 0.0, apexX, apexY)
            dxPos > 0 -> doubleArrayOf(w, y1, w, y2, apexX, apexY)
            else -> doubleArrayOf(0.0, y1, 0.0, y2, apexX, apexY)
        }
    }

    /**
     * 文件里没带可用尖端坐标时（adj 折算的尖端在框内、或浅到只有边长百分之几）用的默认尖端，
     * 方向照 OOXML wedgeRoundRectCallout 的默认（左下），长度按 WPS 实测：尖端约在中心左 0.4 宽、下 1.1 高处
     * （p36 三个气泡量出来是 −0.5w/+0.93h、−0.22w/+1.42h，取中间值）。OOXML 自带的 0.625 高在扁框上只伸出
     * 12% 边长，画出来就是一条看不见的缝。
     */
    internal const val DEFAULT_CALLOUT_ADJ1 = -0.4
    internal const val DEFAULT_CALLOUT_ADJ2 = 1.1

    /** 尖角「伸出边框多少」：底边落在哪条边上就从那条边量。用来识别退化尖角（浅到看不见的就别用了）。 */
    internal fun tailDepth(t: DoubleArray, w: Double, h: Double): Double = when {
        t[1] == h && t[3] == h -> t[5] - h
        t[1] == 0.0 && t[3] == 0.0 -> -t[5]
        t[0] == w && t[2] == w -> t[4] - w
        else -> -t[4]
    }

    /** 页内其它形状的矩形（点单位）+ 是否填充，用来推连接线的方向和箭头端。 */
    internal data class Peer(
        val id: Int, val l: Float, val t: Float, val r: Float, val b: Float, val filled: Boolean,
        /** 这个形状自己带图元预览（图表/OLE 的缓存图），而且不是铺满整页的大图。 */
        val pic: Boolean = false
    )

    /**
     * 图表/图片对象**内部**的纯文字标注（图例标签这类）：WPS 只画字、不画框。
     * 实测 t.ppt 第 25 页「Baseline」「Reduction scenario」两个标签形状落在图表矩形里、
     * 自己没有图元，文件给它们写的线色是主题 tx1(黑)，照画就在图上多出两个空框。
     * 只认「带图元预览、又不是整页底图」的容器，避免把照片页上的正常边框也判掉。
     */
    internal fun isPictureLabel(
        l: Double, t: Double, r: Double, b: Double, sp: PptBinary.EscherShape, peers: List<Peer>
    ): Boolean {
        if (sp.fillBlipIndexes().isNotEmpty()) return false
        return peers.any {
            it.pic && it.id != sp.id && it.l <= l && it.t <= t && it.r >= r && it.b >= b
        }
    }

    /**
     * 连接线的两个端点（返回 x1,y1,x2,y2，箭头在 x2,y2 那端）。
     *
     * 直线连接器的矩形只给出外接框，方向（`\` 还是 `/`）在规范里存在 PPT 层的 CnxAtom/翻转位，
     * 而这类文件（实测 customGeo）整份没有 0x0400，也没有 CnxAtom → 只能按几何推：
     * 取「两个端点到别的形状边框距离之和」更小的那条对角线；箭头端取「贴着的形状不是实心框」的那端
     * （示意图里箭头都指向目标文字，不是指向色块）。两头同性质时按离别的形状中心更近的当箭头端。
     */
    internal fun connectorEnds(self: Int, l: Float, t: Float, r: Float, b: Float, peers: List<Peer>): FloatArray {
        val others = peers.filter { it.id != self }
        fun gap(x: Float, y: Float): Pair<Double, Peer?> {
            var best = Double.MAX_VALUE; var who: Peer? = null
            for (p in others) {
                val dx = maxOf(maxOf(p.l - x, 0f), x - p.r).toDouble()
                val dy = maxOf(maxOf(p.t - y, 0f), y - p.b).toDouble()
                val d = kotlin.math.hypot(dx, dy)
                if (d < best) { best = d; who = p }
            }
            return best to who
        }
        val a1 = gap(l, t).first + gap(r, b).first
        val a2 = gap(r, t).first + gap(l, b).first
        val slash = a2 < a1
        val p1x = if (slash) r else l
        val p1y = t
        val p2x = if (slash) l else r
        val p2y = b
        val g1 = gap(p1x, p1y); val g2 = gap(p2x, p2y)
        // 箭头端 = 贴着的「不是实心填充形状」的那端（示意图里箭头都指向目标文字，不指向色块）；同性质时取离对方中心更近的。
        val filled1 = g1.second?.filled ?: false
        val filled2 = g2.second?.filled ?: false
        val endFirst = if (filled1 != filled2) !filled1 && filled2 else {
            val c1 = g1.second?.let { (it.l + it.r) / 2 to (it.t + it.b) / 2 }
            val c2 = g2.second?.let { (it.l + it.r) / 2 to (it.t + it.b) / 2 }
            val d1 = if (c1 == null) Double.MAX_VALUE else kotlin.math.hypot((p1x - c1.first).toDouble(), (p1y - c1.second).toDouble())
            val d2 = if (c2 == null) Double.MAX_VALUE else kotlin.math.hypot((p2x - c2.first).toDouble(), (p2y - c2.second).toDouble())
            d1 < d2
        }
        return if (endFirst) floatArrayOf(p2x, p2y, p1x, p1y) else floatArrayOf(p1x, p1y, p2x, p2y)
    }

    /**
     * 扇形识别：首尾同点闭合，且存在某个顶点 c，使「从 c 出发距离基本相等」的**连续**一段
     * 顶点 ≥4 个（那就是弧上的折点），其余顶点都比这段半径更靠近 c（那就是半径边）。
     * 实测 p4/p33 的 Pie 形状正是「弧点 7 个 + 圆心 + 半径边再细分 2~3 段」，
     * 所以不能要求所有点等距——半径边上的点明显不等距，早先那样判会把 Pie 3 漏掉、画出棱角。
     * 返回 (圆心, 弧点序列)；认不出返回 null，其它形状一律照旧走折线。
     */
    private fun sectorOf(pts: List<Pair<Double, Double>>): Pair<Pair<Double, Double>, List<Pair<Double, Double>>>? {
        if (pts.size < 6) return null
        val a = pts.first(); val b = pts.last()
        if (kotlin.math.hypot(a.first - b.first, a.second - b.second) > 1e-6) return null
        val body = pts.subList(0, pts.size - 1)
        var best: Pair<Pair<Double, Double>, List<Pair<Double, Double>>>? = null
        for (c in body.indices) {
            val center = body[c]
            fun dist(k: Int) = kotlin.math.hypot(body[k].first - center.first, body[k].second - center.second)
            // 弧点既可能在圆心前面（Pie 3：弧点 0..6 + 圆心 7 + 半径边 8..9），也可能在后面：两个方向都试。
            for (backwards in booleanArrayOf(true, false)) {
                val run = ArrayList<Pair<Double, Double>>()
                var r = -1.0
                var k = if (backwards) c - 1 else c + 1
                while (k in body.indices) {
                    val d = dist(k)
                    if (r < 0) r = d else if (d > r * 1.15 || d < r * 0.85) break
                    if (backwards) run.add(0, body[k]) else run.add(body[k])
                    k += if (backwards) -1 else 1
                }
                if (run.size < 4) continue
                val rr = run.map { kotlin.math.hypot(it.first - center.first, it.second - center.second) }.average()
                if (rr <= 1e-6) continue
                // 剩下的顶点（除圆心外）必须更靠近圆心，那就是半径边；否则不是扇形（圆角矩形的角点会误判）
                val others = body.filterIndexed { j, _ -> j != c && !run.contains(body[j]) }
                if (others.any { kotlin.math.hypot(it.first - center.first, it.second - center.second) > rr * 1.05 }) continue
                if (best == null || run.size > best!!.second.size) best = center to run
            }
        }
        return best
    }

    private fun cylinderPath(r: RectF): Path {
        val rx = r.width() / 2f
        val ry = minOf(r.width(), r.height()) * 0.16f
        val top = r.top + ry
        val bottom = r.bottom - ry
        return Path().apply {
            moveTo(r.left, top)
            lineTo(r.left, bottom)
            arcTo(RectF(r.left, bottom - ry, r.right, bottom + ry), 180f, 180f, false)
            lineTo(r.right, top)
            arcTo(RectF(r.left, r.top, r.right, top + ry), 0f, 180f, false)
            close()
        }
    }

    private fun drawArrows(c: Canvas, sp: PptBinary.EscherShape, r: RectF, color: Int, lw: Float) {
        val size = maxOf(6f, lw * 4)
        if ((sp.prop(PptBinary.P_LINE_START_ARROW) ?: 0) != 0) arrow(c, r.left, r.top, r.right, r.bottom, color, size)
        if ((sp.prop(PptBinary.P_LINE_END_ARROW) ?: 0) != 0) arrow(c, r.right, r.bottom, r.left, r.top, color, size)
    }

    private fun arrow(c: Canvas, x: Float, y: Float, fx: Float, fy: Float, color: Int, size: Float) {
        val ang = kotlin.math.atan2(y - fy, x - fx)
        val bx = x - kotlin.math.cos(ang) * size * 1.4f
        val by = y - kotlin.math.sin(ang) * size * 1.4f
        val p = Path().apply {
            moveTo(x, y)
            lineTo(bx + kotlin.math.cos(ang + Math.PI / 2).toFloat() * size * 0.55f,
                by + kotlin.math.sin(ang + Math.PI / 2).toFloat() * size * 0.55f)
            lineTo(bx + kotlin.math.cos(ang - Math.PI / 2).toFloat() * size * 0.55f,
                by + kotlin.math.sin(ang - Math.PI / 2).toFloat() * size * 0.55f)
            close()
        }
        c.drawPath(p, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL })
    }

    private data class ParagraphLayout(
        val layout: StaticLayout,
        val x: Float,
        val bullet: String?,
        val bulletX: Float,
        val maxSize: Float,
        val before: Float,
        val after: Float
    )

    private fun drawText(
        c: Canvas, ppt: PptBinary, sp: PptBinary.EscherShape, blocks: List<PptBinary.StyledBlock>, r: RectF,
        pal: IntArray, fonts: List<String>, pageBg: Int, centerVertical: Boolean = false,
        // 文字底下真正垫着的东西：有填充的形状就是自己的填充色。拿页面底色做对比兜底会把
        // 深色形状上的白字一律判成「和底同色」再刷成黑字（WPS 里那些白字标题/气泡就是这样丢的）。
        textBg: Int = pageBg
    ) {
        val left = PptBinary.emuToPoints(sp.prop(PptBinary.P_TEXT_LEFT) ?: 91440).toFloat()
        val top = PptBinary.emuToPoints(sp.prop(PptBinary.P_TEXT_TOP) ?: 45720).toFloat()
        val right = PptBinary.emuToPoints(sp.prop(PptBinary.P_TEXT_RIGHT) ?: 91440).toFloat()
        val bottom = PptBinary.emuToPoints(sp.prop(PptBinary.P_TEXT_BOTTOM) ?: 45720).toFloat()

        fun build(fontScale: Float): Pair<List<ParagraphLayout>, Float> {
            val layouts = ArrayList<ParagraphLayout>()
            var total = 0f
            for (block in blocks) {
                val defaultSize = when (block.role) { 0, 1, 6 -> 36; 5 -> 24; 4 -> 14; else -> 18 }
                var num = 0
                for (para in block.paras) {
                    val p = para.para
                    val auto = p.bulletChar and 0x00010000 != 0
                    num = if (auto) num + 1 else 0
                    val bullet = if (para.pieces.any { it.text.isNotBlank() })
                        PptTextLayout.bullet(p, fonts, block.role != 0, num) else null
                    val textOfs = PptTextLayout.indentPoints(p.leftUnits).toFloat()
                    val bulletOfs = PptTextLayout.indentPoints(p.hangingUnits).toFloat()
                    val indent = if (bullet != null) maxOf(textOfs, bulletOfs) else textOfs
                    val width = kotlin.math.ceil(r.width() - left - right - indent).toInt().coerceAtLeast(1)
                    val ss = SpannableStringBuilder()
                    var maxSize = (para.pieces.maxOfOrNull { if (it.sizePt > 0) it.sizePt else defaultSize } ?: defaultSize)
                        .toFloat() * fontScale
                    for (piece in para.pieces) {
                        if (piece.text.isEmpty()) continue
                        val start = ss.length
                        ss.append(piece.text)
                        val baseSize = if (piece.sizePt > 0) piece.sizePt else defaultSize
                        val size = (baseSize.toFloat() * fontScale).toInt().coerceAtLeast(1)
                        maxSize = maxOf(maxSize, size.toFloat())
                        ss.setSpan(AbsoluteSizeSpan(size, true), start, ss.length, 0)
                        if (piece.bold || piece.italic) ss.setSpan(StyleSpan((if (piece.bold) Typeface.BOLD else 0) or (if (piece.italic) Typeface.ITALIC else 0)), start, ss.length, 0)
                        val color = readableColor(ppt.colorOf(piece.color, pal), pal, textBg)
                        ss.setSpan(ForegroundColorSpan(color), start, ss.length, 0)
                        val fn = piece.fontName ?: piece.fontIndex.takeIf { it in fonts.indices }?.let { fonts[it] }
                        if (!fn.isNullOrBlank()) ss.setSpan(TypefaceSpan(fn), start, ss.length, 0)
                    }
                    if (ss.isEmpty()) ss.append(" ")
                    val align = when (p.align) { 1 -> Layout.Alignment.ALIGN_CENTER; 2 -> Layout.Alignment.ALIGN_OPPOSITE; else -> Layout.Alignment.ALIGN_NORMAL }
                    val layout = StaticLayout.Builder.obtain(ss, 0, ss.length, layoutPaint(), width)
                        .setAlignment(align).setLineSpacing(0f, PptTextLayout.lineSpacing(p)).build()
                    val before = (PptTextLayout.spacePoints(p.spaceBeforeRaw)?.toFloat() ?: 0f) * fontScale
                    val after = (PptTextLayout.spacePoints(p.spaceAfterRaw)?.toFloat() ?: 0f) * fontScale
                    layouts.add(ParagraphLayout(
                        layout,
                        r.left + left + indent,
                        bullet,
                        r.left + left + bulletOfs,
                        maxSize,
                        before,
                        after
                    ))
                    total += before + layout.height + after
                }
            }
            return layouts to total
        }

        val available = (r.height() - top - bottom).coerceAtLeast(1f)
        var scale = 1f
        var built = build(scale)
        var attempts = 0
        // 溢出缩字要留可读下限：文件里这两条图表标注（99334「Baseline」框高 26.5pt、99335
        // 「Reduction scenario」框高 16.875pt）声明的是同一档字号，WPS/PowerPoint 直接按声明字号画、
        // 允许略微溢出框外；本机原来一路缩到约 8pt，用户照片里就成了一条糊线。最多只让 15%。
        val fitMin = 0.85f
        while (built.second > available && attempts++ < 5) {
            val next = maxOf(fitMin, scale * available / built.second * 0.98f)
            if (next >= scale) break
            scale = next
            built = build(scale)
        }
        val (layouts, total) = built
        var y = if (centerVertical) r.top + (r.height() - total) / 2f else r.top + top
        val anchor = sp.prop(PptBinary.P_TEXT_ANCHOR) ?: 1
        if (!centerVertical && anchor == 2) y = r.top + (r.height() - total) / 2f
        if (!centerVertical && anchor == 3) y = r.bottom - bottom - total
        val bulletPaint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            isSubpixelText = true
            typeface = Typeface.DEFAULT
            color = defaultTextColor(pal, textBg)
        }
        for (item in layouts) {
            y += item.before
            if (item.bullet != null) {
                bulletPaint.textSize = item.maxSize * 0.55f
                c.drawText(item.bullet, item.bulletX, y + item.layout.getLineBaseline(0), bulletPaint)
            }
            c.save()
            c.translate(item.x, y)
            item.layout.draw(c)
            c.restore()
            y += item.layout.height + item.after
        }
    }

    private fun luminance(color: Int): Double {
        val v = opaque(color)
        return (0.299 * ((v shr 16) and 0xFF) + 0.587 * ((v shr 8) and 0xFF) + 0.114 * (v and 0xFF)) / 255.0
    }

    private fun defaultTextColor(pal: IntArray, pageBg: Int): Int {
        val fg = opaque(pal.getOrNull(1) ?: Color.BLACK)
        if (kotlin.math.abs(luminance(fg) - luminance(pageBg)) >= 0.25) return fg
        return if (luminance(pageBg) > 0.5) Color.BLACK else Color.WHITE
    }

    private fun readableColor(color: Int?, pal: IntArray, pageBg: Int): Int {
        val fallback = defaultTextColor(pal, pageBg)
        if (color == null) return fallback
        val v = opaque(color)
        if (kotlin.math.abs(luminance(v) - luminance(pageBg)) >= 0.2) return v
        return if (kotlin.math.abs(luminance(fallback) - luminance(pageBg)) >= 0.2) fallback else v
    }

    private fun layoutPaint() = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        isSubpixelText = true
    }

    private var lastVectorError: String? = null

    private data class VT(val x: Double, val y: Double, val size: Double, val color: Int, val text: String,
                          val baseline: Boolean, val align: Int = 0)

    private fun drawVector(c: Canvas, pic: PptBinary.Picture, r: RectF, pageBg: Int, pal: IntArray): Boolean {
        lastVectorError = null
        var box: DoubleArray? = null
        val pair = when (pic.type) {
            PptBinary.BLIP_EMF -> EmfSvg.svg(pic.bytes, includeText = false)?.let { o ->
                o.svg to o.texts.map { VT(it.x, it.y, it.size, it.color, it.text, true) }
            }
            PptBinary.BLIP_WMF -> WmfSvg.svg(pic.bytes)?.let { o ->
                box = o.box
                o.svg to o.texts.map { VT(it.x, it.y, it.size, colorRefArgb(it.color), it.text, it.base, it.align) }
            }
            else -> null
        }
        if (pair == null) { lastVectorError = "EMF/WMF 解析返回空"; return false }
        val text = pair.first
        val texts = pair.second
        // WebView 对未闭合 <g> 很宽容，AndroidSVG 是严格 XML 解析器；把 EMF/WMF 重放器漏掉的结束标签补齐。
        val openGroups = Regex("<g(?:\\s|>)").findAll(text).count()
        val closeGroups = Regex("</g>").findAll(text).count()
        val fixed = if (openGroups > closeGroups)
            text.replace("</svg>", "</g>".repeat(openGroups - closeGroups) + "</svg>")
        else text
        return runCatching {
            val svg = com.caverock.androidsvg.SVG.getFromString(fixed)
            c.save()
            svg.renderToCanvas(c, r)
            c.restore()
            val vb = box ?: Regex("viewBox=\"([-0-9.]+) ([-0-9.]+) ([-0-9.]+) ([-0-9.]+)\"")
                .find(fixed)?.groupValues?.drop(1)?.map { it.toDouble() }?.toDoubleArray()
            if (vb != null && vb.size == 4 && texts.isNotEmpty()) {
                val sx = r.width().toDouble() / vb[2]
                val sy = r.height().toDouble() / vb[3]
                // 用户口径：不要全局放大图元文字，只放大该放的那几处标签。这里恢复原口径
                // （取两轴较小值再打九折），单点放大在下面按文字内容判定，不再一刀切。
                val textScale = minOf(sx, sy) * 0.9
                val paint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    isSubpixelText = true
                    typeface = Typeface.DEFAULT
                    textSize = fontPx(texts.first().size, textScale, r)
                }
                for (t in texts) {
                    c.save()
                    c.translate((r.left + (t.x - vb[0]) * sx).toFloat(), (r.top + (t.y - vb[1]) * sy).toFloat())
                    paint.textSize = fontPx(t.size, textScale, r)
                    paint.color = readableColor(t.color, pal, pageBg)
                    // 图元自己声明的对齐要照做：MathType 的公式写的是 TA_CENTER，锚点是字的中心；
                    // 一律按左对齐画，整排字会集体右偏半个字宽，括号和正文就错开了。
                    paint.textAlign = when (t.align) {
                        1 -> Paint.Align.CENTER
                        2 -> Paint.Align.RIGHT
                        else -> Paint.Align.LEFT
                    }
                    val baseline = if (t.baseline) 0f else -paint.fontMetricsInt.ascent.toFloat()
                    c.drawText(t.text, 0f, baseline, paint)
                    c.restore()
                }
            }
            true
        }.onFailure { lastVectorError = it.message }.getOrDefault(false)
    }

    /** 图元文字的最终字号：按纵向比例折算，并兜一道「不得超过图元框高」，防止画幅比例失真把字撑爆。 */
    private fun fontPx(size: Double, scale: Double, r: RectF): Float =
        (size * scale).coerceAtMost(r.height().toDouble()).coerceAtLeast(1.0).toFloat()

    private fun pictureOf(ppt: PptBinary, sp: PptBinary.EscherShape?): PptBinary.Picture? {
        if (sp == null) return null
        for (idx in sp.fillBlipIndexes()) {
            val p = ppt.pictureOf(idx) ?: continue
            if (p.bytes.size >= 64) return p
        }
        return null
    }

    private fun opaque(color: Int): Int = color or 0xFF000000.toInt()

    private fun colorRefArgb(color: Int): Int {
        val r = color and 0xFF
        val g = (color ushr 8) and 0xFF
        val b = (color ushr 16) and 0xFF
        return opaque((r shl 16) or (g shl 8) or b)
    }

    private fun decodeBitmap(pic: PptBinary.Picture): Bitmap? {
        val jpeg = pic.bytes.size > 2 && (pic.bytes[0].toInt() and 0xFF) == 0xFF && (pic.bytes[1].toInt() and 0xFF) == 0xD8
        val png = pic.bytes.size > 8 && (pic.bytes[0].toInt() and 0xFF) == 0x89 && pic.bytes[1] == 0x50.toByte()
        if (!jpeg && !png) return null
        return BitmapFactory.decodeByteArray(pic.bytes, 0, pic.bytes.size)
    }

    private fun short(b: ByteArray, at: Int): Int =
        (((b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)).toShort()).toInt()
}