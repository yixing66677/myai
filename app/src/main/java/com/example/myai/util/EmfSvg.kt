package com.example.myai.util

import java.util.Locale

/**
 * EMF 图元重放 → SVG。
 *
 * 为什么要做：PowerPoint 97 的图表/公式整张存成 EMF，幻灯片正文里一个字都没有。
 * 之前只把里面的**文字**抠出来当占位框（[MetaText.labels]），图本身还是两个大白框——
 * 用户拿官方截图对照后问「这是同一种东西吗」，并指定「现在就做 EMF 重放」。
 *
 * 记录类型号按 `wingdi.h` 的 EMR_* 为准（不凭记忆）：矩形 43、椭圆 42、圆角矩形 44、多边形 3/86、
 * 折线 4/87、多重多边形 8/91、移动 27、画线 54、选对象 37、建笔 38、建刷 39、删对象 40、世界变换 35/36。
 * 坐标口径按 [MS-EMF]：**记录里的坐标已经是设备单位**，只需要再套世界变换，不用管窗口/视口映射。
 *
 * 画不出来的（位图 76/77/81、渐变 118、图案刷、圆弧/扇形）不硬编：跳过并计数，调用方如实注明。
 */
object EmfSvg {

    class Out(val svg: String, val skipped: Int, val elements: Int, val texts: List<Txt> = emptyList())

    class Txt(val x: Double, val y: Double, val size: Double, val color: Int, val text: String)

    private const val HDR = 1
    private const val POLYBEZIER = 2
    private const val POLYGON = 3
    private const val POLYLINE = 4
    private const val POLYBEZIERTO = 5
    private const val POLYLINETO = 6
    private const val POLYPOLYLINE = 7
    private const val POLYPOLYGON = 8
    private const val EOF = 14
    private const val SETPIXELV = 15
    private const val MOVETOEX = 27
    private const val SETWINDOWEXT = 9
    private const val SETWINDOWORG = 10
    private const val SETVIEWPORTEXT = 11
    private const val SETVIEWPORTORG = 12
    private const val OFFSETCLIPRGN = 26
    private const val EXCLUDECLIPRECT = 29
    private const val INTERSECTCLIPRECT = 30
    private const val SAVEDC = 33
    private const val RESTOREDC = 34
    private const val SETWORLDTRANSFORM = 35
    private const val MODIFYWORLDTRANSFORM = 36
    private const val SELECTOBJECT = 37
    private const val CREATEPEN = 38
    private const val CREATEBRUSHINDIRECT = 39
    private const val DELETEOBJECT = 40
    private const val ELLIPSE = 42
    private const val RECTANGLE = 43
    private const val ROUNDRECT = 44
    private const val ARC = 45
    private const val CHORD = 46
    private const val PIE = 47
    private const val EXTSELECTCLIPRGN = 75
    private const val LINETO = 54
    private const val BITBLT = 76
    private const val STRETCHBLT = 77
    private const val STRETCHDIBITS = 81
    private const val EXTCREATEFONTINDIRECTW = 82
    private const val EXTTEXTOUTA = 83
    private const val EXTTEXTOUTW = 84
    private const val POLYGON16 = 86
    private const val POLYLINE16 = 87
    private const val POLYBEZIER16 = 85
    private const val POLYBEZIERTO16 = 88
    private const val POLYLINETO16 = 89
    private const val POLYPOLYLINE16 = 90
    private const val POLYPOLYGON16 = 91
    private const val EXTCREATEPEN = 95
    private const val GRADIENTFILL = 118

    /** 只改状态、不需要画的记录，不计进「跳过了多少」，免得说明里全是噪音。 */
    private val STATE_ONLY = setOf(
        9, 10, 11, 12, 17, 18, 19, 20, 22, 23, 24, 25, 26, 28, 29, 30, 31, 32, 33, 34,
        41, 45, 46, 47, 48, 49, 50, 51, 52, 53, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64,
        65, 66, 67, 68, 70, 71, 72, 73, 74, 75, 78, 79, 80, 92, 93, 94, 96, 97, 98, 99,
        100, 101, 102, 103, 104, 115, 116, 121
    )

    /** @return 不是 EMF、或一条图形都没画出来时返回 null，调用方退回占位框。 */
    fun svg(blip: ByteArray, includeText: Boolean = true): Out? {
        val first = svgImpl(blip, false, includeText)
        // 输出「全扁」＝所有矩形/椭圆高度≈0（实测页 21 的柱图：逻辑坐标 + 窗口映射 + 矩阵记录）。
        // 这种情况下用修正口径（窗口/视口映射 + 正确的 MODIFYWORLDTRANSFORM 偏移）再放一次。
        if (first == null) return null
        val hs = Regex("<(rect|ellipse)[^>]*height=\"(-?[0-9.]+)\"").findAll(first.svg)
            .map { it.groupValues[2].toDouble() }.toList()
        // 第一个 rect 是铺底的白色背景（高度=画幅），不能算进「全扁」判断。
        val elems = hs.drop(1)
        val flat = elems.size >= 6 && elems.max() < 0.75
        if (!flat) return first
        return svgImpl(blip, true, includeText) ?: first
    }

    /** [mapPass]=true 时启用窗口/视口映射与修正后的世界矩阵（只给「全扁」输出兜底用）。 */
    private fun svgImpl(blip: ByteArray, mapPass: Boolean, includeText: Boolean): Out? {
        val d = MetaText.unpack(blip) ?: return null
        if (d.size < 88 || i32(d, 0) != HDR) return null
        val hs = i32(d, 4)
        if (hs != 88 && hs != 108 && hs != 116) return null
        var x0 = i32(d, 8); var y0 = i32(d, 12)
        var w = i32(d, 16) - x0; var h = i32(d, 20) - y0
        if (w <= 0 || h <= 0) {   // 有的片子 bounds 写 0，退到 rclFrame（0.01mm）换成像素
            w = (i32(d, 32) - i32(d, 24)) * 96 / 2540
            h = (i32(d, 36) - i32(d, 28)) * 96 / 2540
            x0 = 0; y0 = 0
        }
        if (w <= 0 || h <= 0 || w > 20000 || h > 20000) return null

        val body = StringBuilder()
        val defs = StringBuilder()
        val clipIds = HashMap<String, Int>()
        // SAVEDC/RESTOREDC 保存的是**整个 DC 状态**：只存裁剪区的话，块内那条
        // 「世界矩阵 ×1/16」不会被撤回，下一块的缩放再乘一次（实测图表图例三个色块
        // 从 8pt 见方缩成 0.5pt 小点，用户看成「只有北美区有个空线框」）。
        val dcStack = ArrayDeque<Array<Any?>>()
        var clip: DoubleArray? = null
        var openKey: String? = null
        val objs = HashMap<Int, Any>()
        var pen = Pen(0, 1)
        var brush: Brush? = null
        var xf = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)
        // 有的图表 EMF 用逻辑坐标 + SETWINDOW/VIEWPORT 映射（实测 37625 页 21 的柱图：
        // SETWINDOWORG(80,176)、SETWINDOWEXT(848,464)），只按设备坐标读会把 Y 全压成 0（整页空白）。
        var mapSet = false
        var wOrgX = 0.0; var wOrgY = 0.0; var wExtX = 1.0; var wExtY = 1.0
        // 没写 SETVIEWPORTEXT 时，视口范围按这份图元的设备画幅（头里的 bounds 宽高）算——
        // 实测页 21 的柱图只写了 window 值，按 1×1 视口会把整张图缩成一个点。
        var vOrgX = 0.0; var vOrgY = 0.0; var vExtX = w.toDouble(); var vExtY = h.toDouble()
        var px = 0.0; var py = 0.0
        var drawn = 0; var skipped = 0

        /**
         * 每条图元元素都要落在**当前裁剪区**里：MS Graph 给每个数据系列/趋势线都开一个
         * `INTERSECTCLIPRECT`（实测 37625 每张图表 13~41 条），不裁就出现用户截图里
         * 「趋势线横穿整张图、斜甩出坐标轴外」那一片乱线。
         * 做法：裁剪区一变就换一个 `<g clip-path="url(#cN)">`，同一个矩形只生成一份 `<clipPath>`。
         */
        fun clipKey(): String? {
            val c = clip ?: return null
            // 交集算空了就别裁：否则这一串元素整批消失（宁可画过头也不能整页空白）。
            if (c[2] <= c[0] || c[3] <= c[1]) return null
            val k = "${c[0].round1()},${c[1].round1()},${c[2].round1()},${c[3].round1()}"
            val id = clipIds.getOrPut(k) {
                defs.append("<clipPath id=\"c").append(clipIds.size).append("\"><rect x=\"")
                    .append(c[0].round1()).append("\" y=\"").append(c[1].round1()).append("\" width=\"")
                    .append((c[2] - c[0]).round1()).append("\" height=\"").append((c[3] - c[1]).round1())
                    .append("\"/></clipPath>")
                clipIds.size
            }
            return "c$id"
        }

        var bx0 = Double.MAX_VALUE; var by0 = Double.MAX_VALUE; var bx1 = -Double.MAX_VALUE; var by1 = -Double.MAX_VALUE
        fun tp(x: Int, y: Int, track: Boolean = true): DoubleArray {
            var wx = (xf[0] * x + xf[2] * y + xf[4]).toDouble()
            var wy = (xf[1] * x + xf[3] * y + xf[5]).toDouble()
            if (mapPass && mapSet) {
                wx = vOrgX + (wx - wOrgX) * if (wExtX != 0.0) vExtX / wExtX else 1.0
                wy = vOrgY + (wy - wOrgY) * if (wExtY != 0.0) vExtY / wExtY else 1.0
            }
            val rx = wx - x0; val ry = wy - y0
            // 画幅按实际内容扩边：有的图表坐标超出头里 bounds（实测页 21 的 2015 柱），
            // 固定 viewBox 会把最右边一根柱切掉。
            if (track && rx.isFinite() && ry.isFinite()) {
                if (rx < bx0) bx0 = rx
                if (ry < by0) by0 = ry
                if (rx > bx1) bx1 = rx
                if (ry > by1) by1 = ry
            }
            return doubleArrayOf(rx, ry)
        }
        fun strokeAttr() = if (pen.none) "stroke=\"none\""
        else "stroke=\"${hex(pen.color)}\" stroke-width=\"${(pen.width.coerceAtLeast(1) * 0.3).round1()}\""
        /** GDI `GetStockObject` 的序号表（[MS-WMF] 2.1.13 / wingdi.h），图元里以 `0x80000000|序号` 出现。 */
        fun applyStock(idx: Int) {
            when (idx) {
                0 -> brush = Brush(0, 0xFFFFFF)      // WHITE_BRUSH
                1 -> brush = Brush(0, 0)            // BLACK_BRUSH
                2 -> brush = Brush(0, 0x404040)     // DKGRAY_BRUSH
                3 -> brush = Brush(0, 0x808080)     // GRAY_BRUSH
                4 -> brush = Brush(0, 0xC0C0C0)     // LTGRAY_BRUSH
                5 -> brush = null                   // NULL_BRUSH / HOLLOW_BRUSH＝不填充
                6 -> pen = Pen(0xFFFFFF, 1)         // WHITE_PEN
                7 -> pen = Pen(0, 1)                // BLACK_PEN
                8 -> pen = Pen(0, 1, none = true)   // NULL_PEN＝不描边
                else -> Unit                        // 10~14 是字体、15 是调色板，不影响形状
            }
        }
        fun fillAttr(): String {
            val b = brush ?: return "fill=\"none\""
            return if (b.style == 0) "fill=\"${hex(b.color)}\""
            else if (b.style == 1 || b.style == 4) "fill=\"none\""
            else { skipped++; "fill=\"none\"" }
        }
        fun emit(s: String?) {
            if (s == null) return
            if (drawn >= MAX_ELEMENTS) return
            drawn++
            val key = clipKey()
            if (key != openKey) {
                if (openKey != null) body.append("</g>")
                body.append(if (key == null) "<g>" else "<g clip-path=\"url(#$key)\">")
                openKey = key
            }
            body.append(s)
        }
        /**
         * 零高度的闭合多边形返回 null：实测 37625 的条形图里有 15 个 `top==bottom==0` 的零值条形，
         * GDI 画不出任何东西，照画就在画布顶边留一条线——正是用户说的「乱七八糟的放射线」。
         */
        fun pathAttr(pts: List<DoubleArray>, close: Boolean): String? {
            if (close) {
                var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
                pts.forEach { if (it[1] < minY) minY = it[1]; if (it[1] > maxY) maxY = it[1] }
                if (maxY - minY < 0.5) return null
            }
            val s = pts.joinToString(" ") { "${it[0].round1()},${it[1].round1()}" }
            return if (close) "<polygon points=\"$s\" ${fillAttr()} ${strokeAttr()}/>"
            else "<polyline points=\"$s\" fill=\"none\" ${strokeAttr()}/>"
        }

        /**
         * 路径记录的点阵起点。两种布局都按 `size` 自洽来判，不写死：
         *  · [MS-EMF] 字面＝`nCount@+8, 点阵@+12`；
         *  · 实测这批 MS Graph 图表＝前面多 16 字节包围盒＝`nCount@+24, 点阵@+28`（93/93 条都是这种，
         *    字面布局 0 条）。按字面读会把包围盒当成点，读出一堆 y=0 的假点贴住画布顶边——
         *    就是用户截图里那把「从左上角放射出去的斜线」。
         * @return (nCount 的绝对偏移, 点阵的绝对偏移)，认不出来返回 (-1, -1)。
         */
        fun pathAt(at: Int, size: Int, stride: Int): Pair<Int, Int> {
            val nStd = i32(d, at)
            if (nStd in 1..8192) {
                val need = 12L + nStd.toLong() * stride
                if (need <= size && size - need <= 4) return at to at + 4
            }
            val nBox = i32(d, at + 16)
            if (nBox in 1..8192) {
                val need = 28L + nBox.toLong() * stride
                if (need <= size && size - need <= 4) return at + 16 to at + 20
            }
            return -1 to -1
        }

        var pos = hs
        var guard = 0
        /**
         * 内嵌 DIB（[MS-EMF] BITBLT/STRETCHBLT/STRETCHDIBITS 的 offBmiSrc/offBitsSrc）：
         * 偏移**相对记录起点**，头和像素数据不连续，交给 [DibPng] 拼成 PNG 贴进 `<image>`。
         */
        fun image(bAt: Int, cbBmi: Int, pAt: Int, cbBits: Int,
                  dx: Int, dy: Int, dwd: Int, dhd: Int): Boolean {
            if (cbBmi <= 0 || cbBits <= 0) return false
            val o = DibPng.png(d, bAt, cbBmi, pAt, cbBits) ?: return false
            val p = tp(dx, dy); val q = tp(dx + dwd, dy + dhd)
            emit("<image x=\"${minOf(p[0], q[0]).round1()}\" y=\"${minOf(p[1], q[1]).round1()}\" " +
                "width=\"${dif(q[0], p[0]).round1()}\" height=\"${dif(q[1], p[1]).round1()}\" " +
                "preserveAspectRatio=\"none\" href=\"${o.uri}\"/>")
            return true
        }
        while (pos + 8 <= d.size && guard++ < 200_000) {
            val type = i32(d, pos)
            val size = i32(d, pos + 4)
            if (size < 8 || pos + size > d.size) break
            val a = pos + 8
            when (type) {
                EOF -> break
                SELECTOBJECT -> {
                    // 句柄高位为 1＝GDI **标准对象**（0x80000000|序号），不在对象表里。
                    // 实测每张图表都大量选它们，尤其 0x80000005=NULL_BRUSH＝「只描边不填充」；
                    // 不认的话画刷会停在上一个系列的颜色上，把折线填成一大块（用户截图里的洋红块）。
                    val h = i32(d, a)
                    if (h < 0) applyStock(h and 0xFFFF)
                    else when (val o = objs[h]) {
                        is Pen -> pen = o
                        is Brush -> brush = o
                        else -> Unit
                    }
                }
                // 参数布局（[MS-EMF] 2.3.2.12 / 2.3.2.9）：
                //   EMR_CREATEPEN           = ipen@+8, LOGPEN{style(4), width.x(4), width.y(4), color(4)}@+12
                //   EMR_CREATEBRUSHINDIRECT = ihBrush@+8, LOGBRUSH{style(4), color(4), hatch(4)}@+12
                //   EMR_EXTCREATEPEN        = ipen@+8, offDescription@+12, LOGPENEX{style,width,color}@+16
                // 少算这一层会把「句柄/宽度」当颜色用（实测扇形全变成 fill=none、描边 #000001）。
                CREATEPEN -> objs[i32(d, a)] = Pen(i32(d, a + 16), i32(d, a + 8))
                EXTCREATEPEN -> objs[i32(d, a)] = Pen(i32(d, a + 16), f32(d, a + 12).toInt())
                CREATEBRUSHINDIRECT -> objs[i32(d, a)] = Brush(i32(d, a + 4), i32(d, a + 8))
                DELETEOBJECT -> objs.remove(i32(d, a))
                EXTCREATEFONTINDIRECTW -> objs[i32(d, a)] = i32(d, a + 8)
                SETWORLDTRANSFORM -> xf = xformOf(d, a)
                // EMF 的窗口/视口映射（参数都是 y 在前、x 在后）：不处理的话这类「逻辑坐标」的图表
                // 会被按设备坐标画成一条线（Y 全塌，整页空白）。
                SETWINDOWEXT -> { wExtY = i32(d, a).toDouble(); wExtX = i32(d, a + 4).toDouble(); mapSet = true }
                SETWINDOWORG -> { wOrgY = i32(d, a).toDouble(); wOrgX = i32(d, a + 4).toDouble(); mapSet = true }
                SETVIEWPORTEXT -> { vExtY = i32(d, a).toDouble(); vExtX = i32(d, a + 4).toDouble(); mapSet = true }
                SETVIEWPORTORG -> { vOrgY = i32(d, a).toDouble(); vOrgX = i32(d, a + 4).toDouble(); mapSet = true }
                MODIFYWORLDTRANSFORM -> {
                    val m = xformOf(d, a)
                    when (i32(d, a + 24)) {
                        1 -> xf = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)
                        2 -> xf = mul(m, xf)
                        3 -> xf = mul(xf, m)
                        else -> xf = m
                    }
                }
                MOVETOEX -> { val p = tp(i32(d, a), i32(d, a + 4)); px = p[0]; py = p[1] }
                LINETO -> {
                    val p = tp(i32(d, a), i32(d, a + 4))
                    emit("<line x1=\"${px.round1()}\" y1=\"${py.round1()}\" x2=\"${p[0].round1()}\" " +
                        "y2=\"${p[1].round1()}\" ${strokeAttr()}/>")
                    px = p[0]; py = p[1]
                }
                SETPIXELV -> {
                    val p = tp(i32(d, a), i32(d, a + 4))
                    emit("<rect x=\"${p[0].round1()}\" y=\"${p[1].round1()}\" width=\"1\" height=\"1\" " +
                        "fill=\"${hex(i32(d, a + 8))}\"/>")
                }
                RECTANGLE, ROUNDRECT -> {
                    val l = tp(i32(d, a), i32(d, a + 4))
                    val r = tp(i32(d, a + 8), i32(d, a + 12))
                    val rx = if (type == ROUNDRECT)
                        (tp(i32(d, a + 16), 0)[0] - tp(0, 0)[0]).let { if (it < 0) -it else it } / 2 else 0.0
                    emit("<rect x=\"${minOf(l[0], r[0]).round1()}\" y=\"${minOf(l[1], r[1]).round1()}\" " +
                        "width=\"${dif(r[0], l[0]).round1()}\" height=\"${dif(r[1], l[1]).round1()}\" " +
                        "rx=\"${maxOf(0.0, rx).round1()}\" ${fillAttr()} ${strokeAttr()}/>")
                }
                ELLIPSE -> {
                    val l = tp(i32(d, a), i32(d, a + 4))
                    val r = tp(i32(d, a + 8), i32(d, a + 12))
                    emit("<ellipse cx=\"${((l[0] + r[0]) / 2).round1()}\" cy=\"${((l[1] + r[1]) / 2).round1()}\" " +
                        "rx=\"${(dif(r[0], l[0]) / 2).round1()}\" ry=\"${(dif(r[1], l[1]) / 2).round1()}\" " +
                        "${fillAttr()} ${strokeAttr()}/>")
                }
                POLYGON, POLYGON16, POLYLINE, POLYLINE16 -> {
                    val wide = type == POLYGON16 || type == POLYLINE16
                    val (cAt, pAt) = pathAt(a, size, if (wide) 4 else 8)
                    if (cAt < 0) skipped++
                    else {
                        val pts = readPoints(d, pAt, i32(d, cAt), wide, ::tp)
                        if (pts.isNotEmpty()) {
                            emit(pathAttr(pts, type == POLYGON || type == POLYGON16))
                            px = pts.last()[0]; py = pts.last()[1]
                        }
                    }
                }
                POLYBEZIER, POLYBEZIER16, POLYBEZIERTO, POLYBEZIERTO16 -> {
                    // 三阶贝塞尔：点数必须是 3n+1（每段两个控制点 + 终点），末点成为新的当前点。
                    val wide = type == POLYBEZIER16 || type == POLYBEZIERTO16
                    val isTo = type == POLYBEZIERTO || type == POLYBEZIERTO16
                    val (cAt, pAt) = pathAt(a, size, if (wide) 4 else 8)
                    if (cAt < 0) skipped++
                    else {
                        val pts = readPoints(d, pAt, i32(d, cAt), wide, ::tp)
                        // 不带起点时点数是 3n+1；「到」类记录起点就是当前点，3n 就够。
                        val need = if (isTo) 3 else 4
                        if (pts.size >= need && (pts.size - need) % 3 == 0) {
                            val sb = StringBuilder()
                            sb.append("M").append(if (isTo) px.round1() else pts[0][0].round1())
                                .append(" ").append(if (isTo) py.round1() else pts[0][1].round1())
                            var i = if (isTo) 0 else 1
                            while (i + 2 < pts.size) {
                                sb.append("C").append(pts[i][0].round1()).append(" ").append(pts[i][1].round1())
                                    .append(" ").append(pts[i + 1][0].round1()).append(" ").append(pts[i + 1][1].round1())
                                    .append(" ").append(pts[i + 2][0].round1()).append(" ").append(pts[i + 2][1].round1())
                                i += 3
                            }
                            // EMF 的路径记录带填充（MS-EMF 2.3.2.x），没刷子时只描边。
                            val fill = if (brush != null) "Z" else ""
                            emit("<path d=\"$sb$fill\" ${fillAttr()} ${strokeAttr()}/>")
                            px = pts.last()[0]; py = pts.last()[1]
                        } else skipped++
                    }
                }
                POLYLINETO, POLYLINETO16 -> {
                    // 从当前点接着画折线（EMR_POLYLINETO）：GDI 的「到」类记录都不吃起点。
                    val wide = type == POLYLINETO16
                    val (cAt, pAt) = pathAt(a, size, if (wide) 4 else 8)
                    if (cAt < 0) skipped++
                    else {
                        val pts = readPoints(d, pAt, i32(d, cAt), wide, ::tp)
                        if (pts.isNotEmpty()) {
                            val sb = StringBuilder("M${px.round1()} ${py.round1()}")
                            for (p in pts) sb.append("L${p[0].round1()} ${p[1].round1()}")
                            emit("<path d=\"$sb\" fill=\"none\" ${strokeAttr()}/>")
                            px = pts.last()[0]; py = pts.last()[1]
                        }
                    }
                }
                POLYPOLYGON, POLYPOLYGON16, POLYPOLYLINE, POLYPOLYLINE16 -> {
                    // 多重路径：nPolygons、总点数、每条点数数组、点阵；同样两种布局按 size 判。
                    val wide = type == POLYPOLYGON16 || type == POLYPOLYLINE16
                    val stride = if (wide) 4 else 8
                    var base = -1
                    for (b in intArrayOf(0, 16)) {
                        val paths = i32(d, a + b); val total = i32(d, a + b + 4)
                        if (paths in 1..4096 && total in 1..65536 &&
                            16L + b + paths.toLong() * 4 + total.toLong() * stride == size.toLong()) { base = b; break }
                    }
                    if (base < 0) skipped++
                    else {
                        val paths = i32(d, a + base)
                        var off = a + base + 8 + paths * 4
                        for (i in 0 until paths) {
                            val c = i32(d, a + base + 8 + i * 4)
                            if (c <= 0 || off > d.size) break
                            val pts = readPoints(d, off, c, wide, ::tp)
                            off += c * stride
                            if (pts.isNotEmpty())
                                emit(pathAttr(pts, type == POLYPOLYGON || type == POLYPOLYGON16))
                        }
                    }
                }
                INTERSECTCLIPRECT -> {
                    val l = tp(i32(d, a), i32(d, a + 4)); val r = tp(i32(d, a + 8), i32(d, a + 12))
                    val nl = minOf(l[0], r[0]); val nt = minOf(l[1], r[1])
                    val nr = maxOf(l[0], r[0]); val nb = maxOf(l[1], r[1])
                    // 零面积的裁剪矩形不采用：实测 37625 页 21 的堆叠柱图 EMF 会给出 top==bottom 的裁剪框，
                    // 照收等于整页被裁空（真机空白）；GDI 回放里这张图是有内容的。
                    if (nr <= nl || nb <= nt) skipped++
                    else clip = if (clip == null) doubleArrayOf(nl, nt, nr, nb) else
                        doubleArrayOf(maxOf(clip!![0], nl), maxOf(clip!![1], nt),
                            minOf(clip!![2], nr), minOf(clip!![3], nb))
                }
                EXCLUDECLIPRECT -> clip = null
                OFFSETCLIPRGN -> {
                    val dx = tp(i32(d, a), 0)[0] - tp(0, 0)[0]; val dy = tp(0, i32(d, a + 4))[1] - tp(0, 0)[1]
                    clip?.let { clip = doubleArrayOf(it[0] + dx, it[1] + dy, it[2] + dx, it[3] + dy) }
                }
                SAVEDC -> dcStack.addLast(arrayOf(xf.copyOf(), pen, brush, clip))
                RESTOREDC -> dcStack.removeLastOrNull()?.let { st ->
                    @Suppress("UNCHECKED_CAST")
                    run {
                        xf = st[0] as FloatArray
                        pen = st[1] as Pen
                        brush = st[2] as Brush?
                        clip = st[3] as DoubleArray?
                    }
                }
                // 扇形/弓形/弧：GDI 给的是包围盒 + 起止半径端点，SVG 用 A 弧线一段。
                // 设备坐标 y 向下，GDI 的「逆时针」在屏幕上就是顺时针，所以 sweep 固定取 1。
                PIE, CHORD, ARC -> {
                    val l = tp(i32(d, a), i32(d, a + 4)); val r = tp(i32(d, a + 8), i32(d, a + 12))
                    val cx = (l[0] + r[0]) / 2; val cy = (l[1] + r[1]) / 2
                    val rx = dif(r[0], l[0]) / 2; val ry = dif(r[1], l[1]) / 2
                    val sx = i32(d, a + 16).toDouble() - x0; val sy = i32(d, a + 20).toDouble() - y0
                    val ex = i32(d, a + 24).toDouble() - x0; val ey = i32(d, a + 28).toDouble() - y0
                    if (rx > 0 && ry > 0) {
                        val a1 = Math.atan2(sy - cy, sx - cx); val a2 = Math.atan2(ey - cy, ex - cx)
                        // 绕法按实测定：37625 那 4 条 PIE 用 `a1-a2`（角度递减）算出的百分比
                        // 正好是官方标签 39/24/24/13%，反过来（`a2-a1`）得到的是补角 61/76/76/87%，
                        // 画出来就是四个大半圆叠成一个「压扁的大圆」。角度递减在 SVG 里＝sweep 0。
                        var delta = a1 - a2
                        while (delta < 0) delta += 2 * Math.PI
                        while (delta > 2 * Math.PI) delta -= 2 * Math.PI
                        val large = if (delta > Math.PI) 1 else 0
                        val p1x = cx + rx * Math.cos(a1); val p1y = cy + ry * Math.sin(a1)
                        val p2x = cx + rx * Math.cos(a2); val p2y = cy + ry * Math.sin(a2)
                        val arc = "A${rx.round1()} ${ry.round1()} 0 $large 0 ${p2x.round1()} ${p2y.round1()}"
                        when (type) {
                            // 饼形＝圆心 → 起点 → 弧 → 回圆心（Z 闭合）。
                            PIE -> emit("<path d=\"M${cx.round1()} ${cy.round1()}L${p1x.round1()} ${p1y.round1()}" +
                                "$arc" + "Z\" ${fillAttr()} ${strokeAttr()}/>")
                            // 弓形＝弧段后用 Z 直接连回起点。
                            CHORD -> emit("<path d=\"M${p1x.round1()} ${p1y.round1()}$arc" +
                                "Z\" ${fillAttr()} ${strokeAttr()}/>")
                            else -> emit("<path d=\"M${p1x.round1()} ${p1y.round1()}$arc\" " +
                                "fill=\"none\" ${strokeAttr()}/>")
                        }
                    } else skipped++
                }
                EXTSELECTCLIPRGN -> {
                    // 路径型区域裁剪（[MS-EMF] EMR_EXTSELECTCLIPRGN）：样本里没出现，按「不裁」处理并报数，
                    // 免得悄悄画过头。
                    clip = null
                    skipped++
                }
                BITBLT, STRETCHBLT -> {
                    // offset 都是相对记录起点的绝对位置（[MS-EMF] 2.3.1.3/2.3.1.4）：
                    // Bounds(16) → xDest +16, yDest, cxDest, cyDest → dwRop → xSrc,ySrc → xformSrc(24)
                    // → BkColor(+68)/usage(+72) → offBmiSrc +76, cbBmiSrc, offBitsSrc, cbBitsSrc。
                    val ok = image(pos + i32(d, a + 76), i32(d, a + 80),
                        pos + i32(d, a + 84), i32(d, a + 88),
                        i32(d, a + 16), i32(d, a + 20), i32(d, a + 24), i32(d, a + 28))
                    if (!ok) skipped++
                }
                STRETCHDIBITS -> {
                    val ok = image(pos + i32(d, a + 40), i32(d, a + 44),
                        pos + i32(d, a + 48), i32(d, a + 52),
                        i32(d, a + 16), i32(d, a + 20), i32(d, a + 64), i32(d, a + 68))
                    if (!ok) skipped++
                }
                GRADIENTFILL, 41 -> skipped++
                else -> if (type !in STATE_ONLY && type != EXTTEXTOUTA && type != EXTTEXTOUTW) skipped++
            }
            pos += size
        }
        // 文字统一由 MetaText 那套实测过的偏移解出，位置一起套世界变换画进图里。
        val fs = (h / 24.0).coerceIn(9.0, 22.0)
        val texts = ArrayList<Txt>()
        val srcTexts = MetaText.emf(d)
        // 文字记录坐标不该套「最后一条」世界变换：MS Graph 的图表把各数据系列变换留在栈顶，
        // 统一套用会把 15 条文字从整幅宽压到角落里（实测 0/20/…/北美区 全挤成黑块）。
        // 判据：套完后的文字跨度比记录原始跨度小太多 → 这一组文字改用原始坐标。
        val mappedPts = srcTexts.map { tp(it.x, it.y, false) }
        val rawPts = srcTexts.map { doubleArrayOf(it.x - x0.toDouble(), it.y - y0.toDouble()) }
        fun spanOf(pts: List<DoubleArray>): Double {
            if (pts.size < 2) return 0.0
            val xs = pts.map { it[0] }; val ys = pts.map { it[1] }
            return maxOf(xs.max() - xs.min(), ys.max() - ys.min())
        }
        val rawTextSpan = spanOf(rawPts)
        val useRawText = srcTexts.size >= 3 && rawTextSpan > 100 &&
            spanOf(mappedPts) < rawTextSpan * 0.4
        // 几何只画到左上角一小块、文字原始坐标却铺满整幅：这份 EMF 的图形需要窗口/视口映射，
        // 用映射口径重画一次（文字在上面那条规则里仍会退回原始坐标）。
        if (!mapPass && mapSet && rawTextSpan > 100 && maxOf(bx1 - bx0, by1 - by0) < rawTextSpan * 0.6) {
            return svgImpl(blip, true, includeText) ?: Out("", skipped, drawn, texts)
        }
        val textPts = if (useRawText) rawPts else mappedPts
        for ((ti, s) in srcTexts.withIndex()) {
            val p = textPts[ti]
            // 字号优先用这条记录自己的外框高（实测图表 EMF 给了 rclFrame：标题 18、刻度 11）。
            // 全图共用一个 fs 会把标题和刻度挤成一样大，叠成真机上那种糊成一团的黑块。
            var size = fs
            // 外框已知 → +8/+12 是框的左上角，基线按框高折算（GetTextExtentPoint 的行高含降部，
            // 直接落到框底会把 descender 切掉）。没框的记录按规范就是 ptlRef＝基线，不再另加行高。
            var lift = size
            if (s.bw > 0 && s.bh > 0) {
                val q = if (useRawText) doubleArrayOf(s.x + s.bw - x0.toDouble(), s.y + s.bh - y0.toDouble())
                else tp(s.x + s.bw, s.y + s.bh, false)
                var dh = q[1] - p[1]
                if (dh < 0) dh = -dh
                if (dh in 6.0..96.0) {
                    size = dh
                    lift = size * 0.82
                }
            }
            s.text.split('\n').forEachIndexed { i, ln ->
                if (ln.isBlank()) return@forEachIndexed
                val y = p[1] + lift + i * size * 1.2
                // 纯文字 EMF 的所有锚点 x 相同，若不把字宽/字高计入包围盒会生成 0 宽 viewBox，
                // AndroidSVG 随即整张空白。这里只扩画幅，不改变文字锚点。
                if (p[0].isFinite() && y.isFinite()) {
                    bx0 = minOf(bx0, p[0])
                    by0 = minOf(by0, y - size)
                    bx1 = maxOf(bx1, p[0] + ln.length * size * 0.62)
                    by1 = maxOf(by1, y + size * 0.25)
                }
                texts.add(Txt(p[0], y, size, 0x000000, ln))
                if (includeText) {
                    emit("<text x=\"${p[0].round1()}\" y=\"${y.round1()}\" " +
                        "font-size=\"${size.round1()}\" font-family=\"sans-serif\" fill=\"#000\">${esc(ln)}</text>")
                }
            }
        }
        // 解开了但一条都没画（只写了状态记录）：回空串，调用方按「没内容」标注，别说成「画不了」。
        if (drawn == 0 && texts.isEmpty()) return Out("", skipped, 0, texts)
        if (openKey != null) body.append("</g>")
        // 画幅按内容实际范围给（见 tp 的注释），再留 1.5% 边；一条几何都没有时退回头部画幅。
        if (bx0 > bx1 || by0 > by1) { bx0 = 0.0; by0 = 0.0; bx1 = w.toDouble(); by1 = h.toDouble() }
        // 文字锚点也可能离谱，但画幅必须以真实几何为准；裁掉超界坐标会把整张图变空白。
        val padX = (bx1 - bx0) * 0.015; val padY = (by1 - by0) * 0.015
        val vx = bx0 - padX; val vy = by0 - padY
        val vw = (bx1 - bx0) + padX * 2; val vh = (by1 - by0) + padY * 2
        val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"${vx.round1()} ${vy.round1()} " +
            "${vw.round1()} ${vh.round1()}\" width=\"100%\" height=\"100%\" " +
            "preserveAspectRatio=\"none\">" +
            (if (defs.isEmpty()) "" else "<defs>$defs</defs>") +
            "<rect x=\"${vx.round1()}\" y=\"${vy.round1()}\" width=\"${vw.round1()}\" height=\"${vh.round1()}\" fill=\"#fff\"/>" +
            body + "</svg>"
        return Out(svg, skipped, drawn, texts)
    }

    private const val MAX_ELEMENTS = 4000

    private fun readPoints(
        d: ByteArray, at: Int, cnt: Int, wide: Boolean, tp: (Int, Int) -> DoubleArray
    ): List<DoubleArray> {
        val n = cnt.coerceIn(0, 8192)
        val out = ArrayList<DoubleArray>(n)
        for (i in 0 until n) {
            if (wide) {
                val o = at + i * 4
                if (o + 4 > d.size) break
                val x = (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
                val y = (d[o + 2].toInt() and 0xFF) or ((d[o + 3].toInt() and 0xFF) shl 8)
                out.add(tp(x.toShort().toInt(), y.toShort().toInt()))
            } else {
                if (at + i * 8 + 8 > d.size) break
                out.add(tp(i32(d, at + i * 8), i32(d, at + i * 8 + 4)))
            }
        }
        return out
    }

    /** 绝对差。原来写成 `else a`（漏减 b），11 磅的标记被算成 106 磅——洋红巨椭圆的真凶。 */
    private fun dif(a: Double, b: Double): Double = if (a < b) b - a else a - b
    private fun xformOf(d: ByteArray, at: Int): FloatArray = FloatArray(6) { i -> f32(d, at + i * 4) }

    /** XFORM 的 (eM11,eM12,eM21,eM22,eDx,eDy) 按行摆成 3×2，和 SVG matrix(a,b,c,d,e,f) 同序。 */
    private fun mul(m: FloatArray, cur: FloatArray): FloatArray {
        fun g(r: Int, c: Int) = m[r * 2 + c]
        fun h(r: Int, c: Int) = cur[r * 2 + c]
        return floatArrayOf(
            g(0, 0) * h(0, 0) + g(0, 1) * h(1, 0),
            g(0, 0) * h(0, 1) + g(0, 1) * h(1, 1),
            g(1, 0) * h(0, 0) + g(1, 1) * h(1, 0),
            g(1, 0) * h(0, 1) + g(1, 1) * h(1, 1),
            g(2, 0) * h(0, 0) + g(2, 1) * h(1, 0) + h(2, 0),
            g(2, 0) * h(0, 1) + g(2, 1) * h(1, 1) + h(2, 1)
        )
    }

    private class Pen(val color: Int, val width: Int, val none: Boolean = false)
    private class Brush(val style: Int, val color: Int)

    private fun Double.round1(): String = String.format(Locale.US, "%.1f", this)
    private fun Double.round2(): String = String.format(Locale.US, "%.2f", this)
    private fun esc(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    /** COLORREF 是 0x00BBGGRR，CSS 要 RRGGBB——不换位就是红蓝互换（实测饼图配色整张偏色）。 */
    private fun hex(v: Int): String {
        val r = v and 0xFF; val g = (v ushr 8) and 0xFF; val b = (v ushr 16) and 0xFF
        return "#%02X%02X%02X".format(r, g, b)
    }

    private fun i32(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 4 > b.size) 0
        else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun f32(b: ByteArray, at: Int): Float = Float.fromBits(i32(b, at))
}
