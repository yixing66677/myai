package com.example.myai.util

import java.util.Locale

/**
 * WMF 图元重放 → SVG。
 *
 * 和 EMF 的区别（[MS-WMF]）：WMF 记录里的坐标是**逻辑单位**，要按 MAPMODE + 窗口/视口
 * 原点与范围折算到设备单位；而且矩形/椭圆这类记录的参数顺序是 `(bottom,right,top,left)`，
 * 点写成 `(Y,X)`——按字面 (x,y) 读会把整张图转置。记录号取自 `wingdi.h` 的 META_*。
 *
 * 为什么要做：实测 `23884_defense_FINAL_OOimport_edit.ppt`（OpenOffice 写的片子）里 73 个图元条目
 * 全是 WMF（blip 类型 0xF01B），只做 EMF 的话这份片子还是一堆空框。
 */
object WmfSvg {

    class Out(
        val svg: String, val skipped: Int, val elements: Int,
        /** 文字不再画进 svg（Android 的 SVGImage 会把它放大几十倍），交给调用方铺 HTML 层。坐标同 svg viewBox。 */
        val texts: List<Txt> = emptyList(),
        val box: DoubleArray = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
    )

    class Txt(val x: Double, val y: Double, val size: Double, val color: Int, val text: String,
              /** 水平对齐：0 左、1 居中、2 右（来自图元的 SETTEXTALIGN，公式全是居中）。 */
              val align: Int = 0,
              /** true = 锚点在基线上（TA_BASELINE），false = 锚点在字顶。 */
              val base: Boolean = false)

    private const val EOF = 0x0000
    private const val SAVEDC = 0x001E
    private const val SETBKMODE = 0x0102
    private const val SETMAPMODE = 0x0103
    private const val SETROP2 = 0x0104
    private const val SETPOLYFILLMODE = 0x0106
    private const val RESTOREDC = 0x0127
    private const val SELECTOBJECT = 0x012D
    private const val SETTEXTALIGN = 0x012E
    private const val DELETEOBJECT = 0x01F0
    private const val SETBKCOLOR = 0x0201
    private const val SETTEXTCOLOR = 0x0209
    private const val SETWINDOWORG = 0x020B
    private const val SETWINDOWEXT = 0x020C
    private const val SETVIEWPORTORG = 0x020D
    private const val SETVIEWPORTEXT = 0x020E
    private const val OFFSETWINDOWORG = 0x020F
    private const val OFFSETVIEWPORTORG = 0x0211
    private const val LINETO = 0x0213
    private const val MOVETO = 0x0214
    private const val CREATEPENINDIRECT = 0x02FA
    private const val CREATEFONTINDIRECT = 0x02FB
    private const val CREATEBRUSHINDIRECT = 0x02FC
    private const val POLYGON = 0x0324
    private const val POLYLINE = 0x0325
    private const val EXTTEXTOUT = 0x0A32
    private const val SCALEWINDOWEXT = 0x0410
    private const val SCALEVIEWPORTEXT = 0x0412
    private const val ELLIPSE = 0x0418
    private const val RECTANGLE = 0x041B
    private const val SETPIXEL = 0x041F
    private const val TEXTOUT = 0x0521
    private const val POLYPOLYGON = 0x0538
    private const val ROUNDRECT = 0x061C
    private const val ESCAPE = 0x0626
    private const val ARC = 0x0817
    private const val BITBLT = 0x0922
    private const val CHORD = 0x0830
    private const val PIE = 0x081A
    private const val STRETCHBLT = 0x0B23
    private const val STRETCHDIB = 0x0F43
    private const val DIBPATTERNBRUSHPT = 0x091C
    private const val CREATEPATTERNBRUSH = 0x01F9
    private const val DIBCREATEPATTERNBRUSH = 0x0142
    private const val SETLAYOUT = 0x0149
    private const val FLOODFILL = 0x0419
    private const val EXTFLOODFILL = 0x0548

    private val STATE_ONLY = setOf(
        0x0035, 0x0037, 0x00f7, 0x0105, 0x0107, 0x0108, 0x012A, 0x012B, 0x012C, 0x0139,
        0x01F9, 0x0142, 0x0149, 0x020A, 0x0220, 0x0228, 0x0231, 0x0234, 0x02FB, 0x0415,
        0x0416, 0x0419, 0x0429, 0x0436, 0x0548, 0x0626, 0x06FF, 0x0922, 0x0B23, 0x091C
    )

    private const val MAX_ELEMENTS = 4000

    fun svg(bytes: ByteArray): Out? {
        val d = MetaText.unpack(bytes) ?: return null
        var at = 0
        // Placeable 头：签名 0x9AC6CDD7（小端），整 22 字节，跳过才是标准 18 字节头。
        if (d.size >= 4 && u32(d, 0) == 0x9AC6CDD7.toInt()) at = 22
        if (d.size < at + 18 + 6) return null
        // 标准头：ftType=1(内存设备上下文)/2(磁盘)，cfHeader=9(字) —— 实测 23884 那批是 `01 00 09 00`。
        val ftType = u16(d, at)
        if (ftType != 0x0001 && ftType != 0x0002) return null
        if (u16(d, at + 2) != 0x0009) return null

        val body = StringBuilder()
        val objs = HashMap<Int, Any>()
        /** 建笔/建刷记录不带句柄（见下面 CREATEPENINDIRECT 的注释），本机自己编号。
         * GDI 回放时句柄从 0 起，**删掉的对象句柄会被下一次创建复用**——实测 37625 页 15/16：
         * 不复用就有 76/144 条 SELECTOBJECT 指空；按「取最小空闲句柄」零指空。 */
        var nextHandle = 0
        val freeHandles = ArrayList<Int>()
        fun allocHandle(): Int {
            if (freeHandles.isNotEmpty()) return freeHandles.removeAt(0)
            return nextHandle++
        }
        var lastObj: Any? = null
        var pen = Pen(0, 1); var brush: Brush? = null
        var textColor = 0
        var mapMode = 1
        var wx0 = 0.0; var wy0 = 0.0; var wx1 = 1.0; var wy1 = 1.0
        var vx0 = 0.0; var vy0 = 0.0; var vx1 = 1.0; var vy1 = 1.0
        var cx = 0.0; var cy = 0.0
        /** 有没有走过 MOVETO/LINETO：给「锚点写成 (0,0)」的文字兜底用。 */
        var cpSeen = false
        /** 最近一次 CREATEFONTINDIRECT 的 lfHeight（逻辑单位，0=没声明过）。 */
        var fontH = 0.0
        /** 字体字符集是不是双字节（GB2312/Big5…）：决定 16 位读法解出的中日韩字算不算乱码。 */
        var fontWide = true
        /** 当前字体是不是 Symbol：公式里的「·」是 Symbol 的 0xB4，按普通编码解会成尖音符。 */
        var symbolFont = false
        /** SETTEXTALIGN 的值：低 2 位是水平对齐（0 左/1 中/2 右），0x18 表示锚点在基线上。
         *  实测 MathType 写的是 0x19=TA_BASELINE|TA_CENTER——按左对齐画会整排字右偏半个字宽。 */
        var tAlign = 0
        var drawn = 0; var skipped = 0
        val minMax = doubleArrayOf(Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE)

        // 逻辑 → 设备：窗口范围是 0 时按 MM_TEXT 原样用（GDI 就是这么规定的）。
        fun map(lx: Double, ly: Double): DoubleArray {
            if (mapMode == 0 || mapMode == 1) return doubleArrayOf(lx, ly)
            val sx = if (wx1 != 0.0) vx1 / wx1 else 1.0
            val sy = if (wy1 != 0.0) vy1 / wy1 else 1.0
            return doubleArrayOf(vx0 + (lx - wx0) * sx, vy0 + (ly - wy0) * sy)
        }
        fun pt(x: Int, y: Int): DoubleArray {
            val p = map(x.toDouble(), y.toDouble())
            for (i in 0 until 2) {
                if (p[i] < minMax[i]) minMax[i] = p[i]
                if (p[i] > minMax[2 + i]) minMax[2 + i] = p[i]
            }
            return p
        }
        /**
         * 数值口径：实测 37625.ppt 页 15 这张 WMF 映射后只落在 `0.1..0.9` 的量级上，
         * 固定 1 位小数会把整条折线四舍五入成十来个点、再叠上按比例算的线宽，就糊成一坨黑。
         * 按量级给小数位：1000 级留 1 位、1 级留 4 位。
         */
        fun n(v: Double): String {
            val a = if (v < 0) -v else v
            val dec = when {
                a >= 1000 -> 0
                a >= 100 -> 1
                a >= 10 -> 2
                a >= 1 -> 3
                else -> 4
            }
            return String.format(Locale.US, "%.${dec}f", v)
        }
        // 线宽先记占位符，出图时按画幅长边折算（见下面 max(w,h)/1500）：
        // PowerPoint 会把图元整体缩到形状尺寸，写死的「0.0012」在大画布 WMF 里会缩成亚像素，线全消失。
        fun strokeAttr() = if (pen.none) "stroke=\"none\""
        else "stroke=\"${hex(pen.color)}\" stroke-width=\"%SW%\""
        /**
         * WMF 的标准对象序号**不是** Win32 `GetStockObject` 那张表（EMF 才是）：
         * [MS-WMF] 2.2.8 里 pen 在 0x01~0x03、brush 在 0x0B~0x10。照 EMF 的表读，
         * `0x8003`（NULL_PEN＝不描边）会被当成 OemFixedFont、`0x800B`（白色画刷）当成 NULL_BRUSH，
         * 一笔一划全落到默认黑 pen 上——实测 37625.ppt 页 15 那坨黑疙瘩就有这一份。
         */
        fun applyStock(idx: Int) {
            when (idx) {
                0x01 -> pen = Pen(0xFFFFFF, 1)          // WHITE_PEN
                0x02 -> pen = Pen(0, 1)                 // BLACK_PEN
                0x03 -> pen = Pen(0, 1, none = true)    // NULL_PEN＝不描边
                0x0B -> brush = Brush(0, 0xFFFFFF)      // WHITE_BRUSH
                0x0C -> brush = Brush(0, 0xC0C0C0)      // LTGRAY_BRUSH
                0x0D -> brush = Brush(0, 0x808080)      // GRAY_BRUSH
                0x0E -> brush = Brush(0, 0x404040)      // DKGRAY_BRUSH
                0x0F -> brush = Brush(0, 0)             // BLACK_BRUSH
                0x10 -> brush = null                    // NULL_BRUSH＝只描边不填充
                else -> Unit
            }
        }
        fun fillAttr(): String {
            val b = brush ?: return "fill=\"none\""
            return if (b.style == 0) "fill=\"${hex(b.color)}\""
            else if (b.style == 1 || b.style == 4) "fill=\"none\"" else { skipped++; "fill=\"none\"" }
        }
        fun emit(s: String) { if (drawn < MAX_ELEMENTS) { drawn++; body.append(s) } }
        fun rectOf(x: DoubleArray, y: DoubleArray, rx: Double) {
            emit("<rect x=\"${n(x[0])}\" y=\"${n(y[0])}\" width=\"${n(x[1] - x[0])}\" " +
                "height=\"${n(y[1] - y[0])}\" rx=\"${n(rx)}\" ${fillAttr()} ${strokeAttr()}/>")
        }
        fun poly(pts: List<DoubleArray>, close: Boolean) {
            if (pts.isEmpty()) return
            val s = pts.joinToString(" ") { "${n(it[0])},${n(it[1])}" }
            emit(if (close) "<polygon points=\"$s\" ${fillAttr()} ${strokeAttr()}/>"
            else "<polyline points=\"$s\" fill=\"none\" ${strokeAttr()}/>")
        }
        class PieArc(
            val cx: Double, val cy: Double, val rx: Double, val ry: Double,
            val a1: Double, val a2: Double, val fill: String, val stroke: String
        )
        val pieBuf = ArrayList<PieArc>()
        fun emitPie(p: PieArc, cx: Double, cy: Double, rx: Double, ry: Double) {
            val p1x = cx + rx * Math.cos(p.a1); val p1y = cy + ry * Math.sin(p.a1)
            val p2x = cx + rx * Math.cos(p.a2); val p2y = cy + ry * Math.sin(p.a2)
            var d = p.a2 - p.a1
            while (d < 0) d += 2 * Math.PI
            while (d > 2 * Math.PI) d -= 2 * Math.PI
            val large = if (d > Math.PI) 1 else 0
            emit("<path d=\"M${n(cx)} ${n(cy)}L${n(p1x)} ${n(p1y)}A${n(rx)} ${n(ry)} 0 $large 1 ${n(p2x)} ${n(p2y)}\" " +
                "${p.fill} ${p.stroke}/>")
        }
        /**
         * 一组连续的 META_PIE：MS Graph 常把每个扇区按**各自的包围盒**导出（四个扇区各自一个椭圆），
         * 照单全收就成了「四块散在 2×2、中间留个方孔」。判据（通用）：这些扇区的角跨度拼满 360°、
         * 半径相差不超过 20% → 认为是一张饼，按平均圆心/半径合成整圆再画。
         * 实测 37625 页 16：Mumbai 四片 112/66/107/74° 拼满，合成后与官方一致；
         * Delhi 三片 74/22/4% 也会合成整圆（官方是炸开的，扇区之间的小缝会没有，但色块与占比对）。
         */
        fun flushPies() {
            if (pieBuf.isEmpty()) return
            val arr = ArrayList(pieBuf)
            pieBuf.clear()
            val n = arr.size
            fun r(p: PieArc) = (p.rx + p.ry) / 2
            // 并查集：圆心相近、半径接近的扇区归为一组（MS Graph 每个扇区各自带一个小椭圆，
            // 圆心会散在 0.2~0.5r 的范围里）。之后每组看角跨度是否拼满 360°。
            val parent = IntArray(n) { it }
            fun find(x: Int): Int { var i = x; while (parent[i] != i) i = parent[i]; return i }
            fun union(a: Int, b: Int) { parent[find(a)] = find(b) }
            for (i in 0 until n) for (j in i + 1 until n) {
                val ri = r(arr[i]); val rj = r(arr[j])
                if (ri <= 0 || rj <= 0) continue
                if (kotlin.math.abs(ri - rj) > 0.25 * maxOf(ri, rj)) continue
                val dx = arr[i].cx - arr[j].cx; val dy = arr[i].cy - arr[j].cy
                if (Math.sqrt(dx * dx + dy * dy) <= 0.75 * minOf(ri, rj)) union(i, j)
            }
            val merged = HashMap<Int, DoubleArray>()   // 组根 → (cx,cy,rx,ry)
            val groups = HashMap<Int, MutableList<Int>>()
            for (i in 0 until n) groups.getOrPut(find(i)) { ArrayList() }.add(i)
            for ((root, idxs) in groups) {
                if (idxs.size < 2) continue
                var sum = 0.0; var sx = 0.0; var sy = 0.0; var srx = 0.0; var sry = 0.0
                for (i in idxs) {
                    val p = arr[i]
                    var d = p.a2 - p.a1
                    while (d < 0) d += 2 * Math.PI
                    sum += d
                    sx += p.cx; sy += p.cy; srx += p.rx; sry += p.ry
                }
                if (kotlin.math.abs(sum - 2 * Math.PI) > 0.4) continue
                val k = idxs.size.toDouble()
                merged[root] = doubleArrayOf(sx / k, sy / k, srx / k, sry / k)
            }
            for (i in 0 until n) {
                val p = arr[i]
                val m = merged[find(i)]
                if (m != null) emitPie(p, m[0], m[1], m[2], m[3]) else emitPie(p, p.cx, p.cy, p.rx, p.ry)
            }
        }
        class RawText(val x: Double, val y: Double, val line: Int, val color: Int, val text: String,
                      val fh: Double, val align: Int, val base: Boolean)
        val rawTexts = ArrayList<RawText>()
        /** MathType 写在私有记录里的 MTEF 载荷（公式的分组读法），走记录流时顺手收下来。 */
        val escapes = ArrayList<ByteArray>()
        fun text(x: Int, y: Int, s: String) {
            if (s.isBlank()) return
            // 有些写件（实测 PowerPoint 公式编辑器导出的 WMF）把 EXTTEXTOUT 的锚点写成 (0,0)，
            // 真正落点靠前面的 META_MOVETO 走「当前位置」（TA_UPDATECP 那套）。这种就用画笔位置，
            // 否则整串文字全叠在画布原点，公式等于没画。
            val p = if (x == 0 && y == 0 && cpSeen) {
                if (cx < minMax[0]) minMax[0] = cx
                if (cy < minMax[1]) minMax[1] = cy
                if (cx > minMax[2]) minMax[2] = cx
                if (cy > minMax[3]) minMax[3] = cy
                doubleArrayOf(cx, cy)
            } else pt(x, y)
            // lfHeight 和锚点必须同一口径：map() 在 mapMode 0/1 下是「原样不折算」，
            // 这里跟着不折算，否则按窗口范围一除，字号会被压到千分之一量级。
            val sy = if (mapMode == 0 || mapMode == 1 || wy1 == 0.0) 1.0 else vy1 / wy1
            val fh = if (fontH > 0 && sy.isFinite() && sy > 0) fontH * sy else 0.0
            s.split('\n').forEachIndexed { i, ln ->
                if (ln.isBlank()) return@forEachIndexed
                rawTexts.add(RawText(p[0], p[1], i, textColor, ln, fh, tAlign and 0x03, (tAlign and 0x18) == 0x18))
            }
        }

        var pos = at + 18
        // SAVEDC/RESTOREDC 要连坐标映射一起存取：图表给每个扇区/图例各设一套窗口，
        // 不进栈的话后一个扇区会沿用前一个的映射，实测页 16 的饼图整块散成四个象限。
        class DcState(
            val mapMode: Int, val wx0: Double, val wy0: Double, val wx1: Double, val wy1: Double,
            val vx0: Double, val vy0: Double, val vx1: Double, val vy1: Double,
            val pen: Pen, val brush: Brush?, val textColor: Int
        )
        val dcStack = ArrayDeque<DcState>()
        var guard = 0
        while (pos + 6 <= d.size && guard++ < 200_000) {
            // 实测（23884 三份 WMF 都能一路走到末尾 EOF）：记录头是 `u32 尺寸(字) + u16 动作码`，
            // 参数从 +6 起——不是 [MS-WMF] 字面的 u16 尺寸 + u16 动作码。按字面读第一条就成了
            // 「size=5, func=0=EOF」，整张图直接被判成空。t.ppt 的公式图元也按这个口径自洽
            // （rec1 = SETBKCOLOR，参数是 4 字节 COLORREF 00 FF FF FF，只有 +6 起才刚好落在记录末尾）。
            val size = u32(d, pos) and 0xFFFF
            val fn = u16(d, pos + 4)
            if (size < 3) break
            val a = pos + 6                       // 参数起点
            val end = pos + size * 2
            if (end > d.size) break
            fun w(i: Int) = u16(d, a + i)
            fun sw(i: Int): Int { val v = w(i); return if (v > 0x7FFF) v - 0x10000 else v }
            fun dw(i: Int) = u32(d, a + i)
            when (fn) {
                EOF -> break
                SAVEDC -> {
                    dcStack.addLast(DcState(mapMode, wx0, wy0, wx1, wy1, vx0, vy0, vx1, vy1, pen, brush, textColor))
                }
                RESTOREDC -> {
                    val st = dcStack.removeLastOrNull()
                    if (st != null) {
                        mapMode = st.mapMode
                        wx0 = st.wx0; wy0 = st.wy0; wx1 = st.wx1; wy1 = st.wy1
                        vx0 = st.vx0; vy0 = st.vy0; vx1 = st.vx1; vy1 = st.vy1
                        pen = st.pen; brush = st.brush; textColor = st.textColor
                    }
                }
                SELECTOBJECT -> {
                    // WMF 里标准对象句柄是 `0x8000|序号`（表见 [applyStock]，和 EMF 那张不一样）。
                    // 设备对象优先取「最近创建的那个」：实测这批 WMF 的建笔/建刷记录不带句柄，
                    // 记录里的 13、8 之类是写件侧的 GDI 句柄，和本机编号对不上号，硬按数字查会拿错笔。
                    val h = w(0)
                    if ((h and 0x8000) != 0) applyStock(h and 0xFF)
                    else when (val o = objs[h] ?: lastObj) {
                        is Pen -> pen = o
                        is Brush -> brush = o
                        else -> Unit
                    }
                }
                CREATEPENINDIRECT -> {
                    // 实测页 15 那张 WMF 的 66 条建笔记录全是 8 字长，参数就是 LOGPEN 本身
                    // `{样式, 宽x, 宽y, 色(2字)}`——**不带句柄**。照 [MS-WMF] 字面去第 8 个字取句柄，
                    // 对象一条都进不了表，SELECTOBJECT 全落空，整张图都拿默认黑笔黑刷画＝那坨黑疙瘩。
                    // 所以按创建顺序自己编号；选中时对不上就退回「最近创建的那个」。
                    // 样式 5 = PS_NULL（只占位不描边），不认的话面积图会被黑笔再描一遍。
                    val p = Pen(dw(6), if (w(2) > 0) w(2) else 1, none = w(0) == 5)
                    objs[allocHandle()] = p
                    lastObj = p
                }
                CREATEBRUSHINDIRECT -> {
                    val b = Brush(w(0), dw(2))
                    objs[allocHandle()] = b
                    lastObj = b
                }
                DELETEOBJECT -> {
                    val h = w(0)
                    if (objs.remove(h) != null) freeHandles.add(h.also { freeHandles.sort() })
                    lastObj = null
                }
                CREATEFONTINDIRECT -> {
                    // LOGFONT 首字段是 lfHeight（逻辑单位，负值=按字符高度）。字号得跟着它走：
                    // 公式图元是 8:1 的扁画幅，用「画幅短边/30」只有 1pt 量级，等于没画。
                    val lh = sw(0)
                    if (lh != 0) fontH = if (lh < 0) -lh.toDouble() else lh.toDouble()
                    // lfCharSet 是第 13 字节（ italic/underline/strikeout 各占 10/11/12）。
                    // GB2312=0x86、Big5=0x88 才算「这文件真可能写双字节字」；MathType 的公式字体
                    // 是 ANSI(0)/OEM(1)，用它把「16 位读出中日韩字」判成乱码。
                    fontWide = (d[a + 13].toInt() and 0xFF) >= 0x80
                    // lfFaceName 在 LOGFONT 的第 18 字节起（14/15 是精确度，16/17 是质量与字距族），
                    // 32 字节 ANSI。实测公式用两套字体：括号是 "Symbol"（0xB4 在 Symbol 里就是居中点
                    // 「·」）、正文是 "Times New Roman"。
                    val faceAt = minOf(a + 18, end)
                    var faceEnd = faceAt
                    while (faceEnd < end && d[faceEnd].toInt() != 0) faceEnd++
                    symbolFont = String(d, faceAt, faceEnd - faceAt, Charsets.ISO_8859_1)
                        .startsWith("Symbol", ignoreCase = true)
                    // 字体只占一个句柄位，本机不画字形属性；不占位后面的 SELECT 会整体错一位。
                    objs[allocHandle()] = FontObj
                }
                SETTEXTALIGN -> tAlign = w(0)
                SETTEXTCOLOR -> textColor = dw(0)
                SETMAPMODE -> mapMode = w(0)
                SETWINDOWORG -> { wy0 = sw(0).toDouble(); wx0 = sw(2).toDouble() }
                SETWINDOWEXT -> { wy1 = sw(0).toDouble(); wx1 = sw(2).toDouble() }
                SETVIEWPORTORG -> { vy0 = sw(0).toDouble(); vx0 = sw(2).toDouble() }
                SETVIEWPORTEXT -> { vy1 = sw(0).toDouble(); vx1 = sw(2).toDouble() }
                OFFSETWINDOWORG -> { wx0 += sw(2).toDouble(); wy0 += sw(0).toDouble() }
                OFFSETVIEWPORTORG -> { vx0 += sw(2).toDouble(); vy0 += sw(0).toDouble() }
                SCALEWINDOWEXT -> {
                    val num = dw(0).toDouble(); val den = dw(4).toDouble()
                    if (den != 0.0) { wx1 = wx1 * num / den; wy1 = wy1 * num / den }
                }
                SCALEVIEWPORTEXT -> {
                    val num = dw(0).toDouble(); val den = dw(4).toDouble()
                    if (den != 0.0) { vx1 = vx1 * num / den; vy1 = vy1 * num / den }
                }
                MOVETO -> { val p = pt(sw(2), sw(0)); cx = p[0]; cy = p[1]; cpSeen = true }
                LINETO -> {
                    val p = pt(sw(2), sw(0))
                    emit("<line x1=\"${n(cx)}\" y1=\"${n(cy)}\" x2=\"${n(p[0])}\" y2=\"${n(p[1])}\" ${strokeAttr()}/>")
                    cx = p[0]; cy = p[1]; cpSeen = true
                }
                SETPIXEL -> {
                    val p = pt(sw(2), sw(0))
                    emit("<rect x=\"${n(p[0])}\" y=\"${n(p[1])}\" width=\"1\" height=\"1\" fill=\"${hex(dw(4))}\"/>")
                }
                RECTANGLE, ELLIPSE, ROUNDRECT -> {
                    // 参数顺序按 [MS-WMF] 是 (yBottom, xRight, yTop, xLeft)，按 (x,y) 字面读会整张转置。
                    val lo = pt(sw(6), sw(0))     // (xLeft, yBottom)
                    val hi = pt(sw(2), sw(4))     // (xRight, yTop)
                    val x = doubleArrayOf(minOf(lo[0], hi[0]), maxOf(lo[0], hi[0]))
                    val y = doubleArrayOf(minOf(lo[1], hi[1]), maxOf(lo[1], hi[1]))
                    when (fn) {
                        ELLIPSE -> emit("<ellipse cx=\"${n((x[0] + x[1]) / 2)}\" cy=\"${n((y[0] + y[1]) / 2)}\" " +
                            "rx=\"${n((x[1] - x[0]) / 2)}\" ry=\"${n((y[1] - y[0]) / 2)}\" " +
                            "${fillAttr()} ${strokeAttr()}/>")
                        ROUNDRECT -> {
                            val rx = dif(pt(sw(6) + w(8), sw(0))[0], lo[0]) / 2
                            rectOf(x, y, rx)
                        }
                        else -> rectOf(x, y, 0.0)
                    }
                }
                POLYGON, POLYLINE -> {
                    val cnt = w(0).coerceIn(0, 8192)
                    val pts = ArrayList<DoubleArray>(cnt)
                    for (i in 0 until cnt) pts.add(pt(sw(2 + i * 4), sw(4 + i * 4)))
                    poly(pts, fn == POLYGON)
                    pts.lastOrNull()?.let { cx = it[0]; cy = it[1] }
                }
                POLYPOLYGON -> {
                    val n = w(0).coerceIn(0, 1024)
                    val counts = ArrayList<Int>()
                    for (i in 0 until n) counts.add(w(2 + i * 2))
                    var off = 2 + n * 2
                    for (c in counts) {
                        val pts = ArrayList<DoubleArray>(c.coerceAtMost(8192))
                        for (i in 0 until c.coerceAtMost(8192)) {
                            pts.add(pt(sw(off + i * 4), sw(off + 2 + i * 4)))
                        }
                        off += c * 4
                        poly(pts, true)
                    }
                }
                TEXTOUT -> {
                    val cnt = w(0)
                    val s = str(d, a + 2, cnt, false)
                    val base = a + 2 + ((cnt + 1) / 2) * 2
                    text(u16(d, base + 2).signed16(), u16(d, base).signed16(), s)
                }
                EXTTEXTOUT -> {
                    // 摆法有两种（A＝[MS-WMF] 字面 nChars,fOptions,pt,rclBox,串；B＝实测这批片子
                    // pt{nChars,fOptions,串}），字符又分单双字节——四种组合挑**「串正好填到记录末尾」**
                    // 的那个：实测页 15/24 的英文标签是把 8 位串塞进 EXTTEXTOUT，按 16 位解出的
                    // 「敖楨汣」其实是 "Achilles" 两字节并成了一个字；2cade 那批中文确实是 16 位。
                    // A 布局按 [MS-WMF] 2.1.4.1.2.41：nChars, fOptions, Y, X, rclBox(8), 串
                    // ——锚点在字 4/6 上，不是 0/2（写成 0/2 会把 nChars 当 Y，整串文字全堆在 (0,0)）。
                    val nA = w(0); val yA = sw(4); val xA = sw(6)
                    val nB = w(4); val yB = sw(0); val xB = sw(2)
                    fun tryAt(strAt: Int, cnt: Int, kb: Int, x: Int, y: Int, tight: Boolean): Boolean {
                        if (cnt <= 0 || cnt > 4096) return false
                        val used = strAt + cnt * kb
                        if (used > end) return false
                        if (tight && end - used > 2) return false
                        val s = str(d, strAt, cnt, kb == 2)
                        // 单字节口径：整串必须是可打印 ASCII 才算数——真中文的 UTF-16 拆成单字节
                        // 一定带 0x00~0x1F、0x80 以上的字节（"分"=06 52），靠这条把 8 位串和 16 位串分开。
                        // 这条比 `readable` 宽松：坐标轴上有 "(" / "(_)" 这种纯符号标签，要求含字母数字
                        // 会把它们退回 16 位解，就成了「礨」「弨舩」。
                        if (kb == 1) {
                            if (s.any { it != '\n' && it.code < 0x20 }) return false
                            // 单字节口径：整串必须是可打印 ASCII 才算数——真中文的 UTF-16 拆成单字节
                            // 一定带 0x00~0x1F、0x80 以上的字节（"分"=06 52），靠这条把 8 位串和 16 位串分开。
                            // 这条比 `readable` 宽松：坐标轴上有 "(" / "(_)" 这种纯符号标签，要求含字母数字
                            // 会把它们退回 16 位解，就成了「礨」「弨舩」。
                            // 例外：Symbol 字体（公式的大括号/乘号）本来就用 0x80 以上的字位，必须放行。
                            if (!symbolFont && s.any { it.code > 0x7E }) return false
                            text(x, y, if (symbolFont) symbolize(s) else s.trim())
                            return true
                        }
                        if (!readable(s)) return false
                        // 字体声明是单字节字符集（MathType 是 ANSI/OEM），却按 16 位读出中日韩字，
                        // 那一定是把两个 ASCII 字节并成了一个字（实测「·」被读成「涴」）。
                        if (!fontWide && s.any { it in '一'..'鿿' }) return false
                        text(x, y, s)
                        return true
                    }
                    // 顺序按实测调过：B 口径的单字节串必须排第一，否则 t.ppt 公式里
                    // 只有 1 个字符的 "(" 会被当成 16 位串读成「礨」。
                    val ok = tryAt(a + 8, nB, 1, xB, yB, false) ||
                        tryAt(a + 16, nA, 2, xA, yA, true) || tryAt(a + 8, nB, 2, xB, yB, true) ||
                        tryAt(a + 16, nA, 1, xA, yA, false) ||
                        tryAt(a + 16, nA, 2, xA, yA, false) || tryAt(a + 8, nB, 2, xB, yB, false)
                    if (!ok) skipped++
                }
                ARC, CHORD, PIE -> {
                    // 两种参数序都存在：
                    //  A（[MS-WMF] 字面）：w0..w3 包围盒 (yb,xr,yt,xl)，w4..w7 起止半径端点；
                    //  B（MS Graph 实测）：w0..w3 起止半径端点，w4..w7 包围盒两角。
                    // 判别依据：半径端点必须**落在包围盒椭圆的圆周上**——算两种读法的贴合度取小的。
                    // 37625 页 16 用 B（点都在圆周上，角度 112/66/107/74°＝31/18/30/21%）；
                    // 按 A 读四条扇区各缩进一个小包围盒，饼就成了四块散的。
                    fun cand(bbox3: Boolean): Triple<DoubleArray, DoubleArray, DoubleArray> {
                        val st = if (bbox3) pt(sw(10), sw(8)) else pt(sw(2), sw(0))
                        val en = if (bbox3) pt(sw(14), sw(12)) else pt(sw(6), sw(4))
                        val c1 = if (bbox3) pt(sw(6), sw(0)) else pt(sw(10), sw(8))
                        val c2 = if (bbox3) pt(sw(2), sw(4)) else pt(sw(14), sw(12))
                        return Triple(st, en, doubleArrayOf(minOf(c1[0], c2[0]), minOf(c1[1], c2[1]),
                            maxOf(c1[0], c2[0]), maxOf(c1[1], c2[1])))
                    }
                    fun fit(t: Triple<DoubleArray, DoubleArray, DoubleArray>): Double {
                        val bb = t.third
                        val rx0 = (bb[2] - bb[0]) / 2; val ry0 = (bb[3] - bb[1]) / 2
                        if (rx0 <= 0 || ry0 <= 0) return 9.0
                        val cx0 = (bb[0] + bb[2]) / 2; val cy0 = (bb[1] + bb[3]) / 2
                        fun d(p: DoubleArray): Double {
                            val dx = (p[0] - cx0) / rx0; val dy = (p[1] - cy0) / ry0
                            return kotlin.math.abs(Math.sqrt(dx * dx + dy * dy) - 1.0)
                        }
                        return maxOf(d(t.first), d(t.second))
                    }
                    val a = cand(true); val b = cand(false)
                    val useB = fit(b) <= fit(a)
                    val pick = if (useB) b else a
                    val st = pick.first; val en = pick.second
                    val bb = pick.third
                    val lx = bb[0]; val ty = bb[1]; val rx2 = bb[2]; val by = bb[3]
                    val cx = (lx + rx2) / 2; val cy = (ty + by) / 2
                    val rx = (rx2 - lx) / 2; val ry = (by - ty) / 2
                    if (rx > 0 && ry > 0) {
                        val a1 = Math.atan2(st[1] - cy, st[0] - cx)
                        val a2 = Math.atan2(en[1] - cy, en[0] - cx)
                        if (fn == PIE) {
                            // B 口径角度递增；A 口径递减＝把起止换过来，统一成「递增」入缓冲。
                            val s0 = if (useB) a1 else a2
                            val e0 = if (useB) a2 else a1
                            pieBuf.add(PieArc(cx, cy, rx, ry, s0, e0, fillAttr(), strokeAttr()))
                        } else {
                            var delta = if (useB) a2 - a1 else a1 - a2
                            while (delta < 0) delta += 2 * Math.PI
                            while (delta > 2 * Math.PI) delta -= 2 * Math.PI
                            val large = if (delta > Math.PI) 1 else 0
                            val p1x = cx + rx * Math.cos(a1); val p1y = cy + ry * Math.sin(a1)
                            val p2x = cx + rx * Math.cos(a2); val p2y = cy + ry * Math.sin(a2)
                            val arc = "A${n(rx)} ${n(ry)} 0 $large ${if (useB) 1 else 0} ${n(p2x)} ${n(p2y)}"
                            when (fn) {
                                CHORD -> emit("<path d=\"M${n(p1x)} ${n(p1y)}$arc\" " +
                                    "${fillAttr()} ${strokeAttr()}/>")
                                else -> emit("<path d=\"M${n(p1x)} ${n(p1y)}$arc\" fill=\"none\" ${strokeAttr()}/>")
                            }
                        }
                    } else skipped++
                }
                STRETCHDIB -> {
                    // [MS-WMF] 2.3.1.6：{Rop4, wUsage, ySrc, xSrc, cySrc, cxSrc, yDest, xDest, cyDest, cxDest, DIB}
                    // 逻辑单位，和别的记录一样走 map()；像素数据紧跟在描述头后面（连续 DIB）。
                    val cyD = sw(9); val cxD = sw(10)
                    val o = DibPng.png(d, a + 22, end - (a + 22))
                    if (o == null) skipped++
                    else {
                        val p = pt(sw(8), sw(7))
                        val q = map((sw(8) + cxD).toDouble(), (sw(7) + cyD).toDouble())
                        for (i in 0 until 2) {
                            val lo = minOf(p[i], q[i]); val hi = maxOf(p[i], q[i])
                            if (lo < minMax[i]) minMax[i] = lo
                            if (hi > minMax[2 + i]) minMax[2 + i] = hi
                        }
                        emit("<image x=\"${n(minOf(p[0], q[0]))}\" y=\"${n(minOf(p[1], q[1]))}\" " +
                            "width=\"${n(dif(q[0], p[0]))}\" height=\"${n(dif(q[1], p[1]))}\" " +
                            "preserveAspectRatio=\"none\" href=\"${o.uri}\"/>")
                    }
                }
                BITBLT, STRETCHBLT, FLOODFILL, EXTFLOODFILL,
                DIBPATTERNBRUSHPT, CREATEPATTERNBRUSH, DIBCREATEPATTERNBRUSH -> skipped++
                // MathType 的私有记录：不是可画图元，但里面带着公式的真实分组（MTEF），收下来。
                ESCAPE -> if (end - a > 16) escapes.add(d.copyOfRange(a, end))
                else -> if (fn !in STATE_ONLY && fn != SAVEDC && fn != RESTOREDC && fn != ESCAPE &&
                    fn != SETBKMODE && fn != SETROP2 && fn != SETPOLYFILLMODE && fn != SETTEXTALIGN
                ) skipped++
            }
            pos = end
        }
        flushPies()
        var mtefRebuilt = false
        // MathType 那份 WMF 预览里，「·」左边那组文字的锚点是退化的：括号和内容互相压字
        // （「(_)」在 x=52、「Vehiclekms」在 x=154，后者自己就有约 1900 单位宽），第二个公式
        // 还把两个词连成一条「VehiclesUtilisation」。分组读法在它一并写进 WMF 的 MTEF 私有
        // 记录里。这里用 MTEF 把「·」左边按字符顺序重排（这就是标准的 (内容) ），「·」右边
        // 保留文件自己的坐标（实测分子在上、分母在下、大括号间距都是准的）；只有当文件在
        // 大括号中间什么都没写、而 MTEF 有内容时，才按 MTEF 把那一组词补进括号之间。
        if (escapes.isNotEmpty() && rawTexts.isNotEmpty()) {
            val p = MtefEq.payloads(d).firstOrNull()?.let { MtefEq.parts(it) }
            val dotT = rawTexts.firstOrNull { it.text == "·" }
            if (p != null && dotT != null && p.left.isNotEmpty()) {
                val sizes = rawTexts.map { it.fh }.filter { it > 0 }
                val bodyFs = sizes.minOrNull() ?: 300.0
                val bigFs = sizes.maxOrNull() ?: bodyFs
                // 左右按 x 切，不能按记录顺序：实测两个大括号记录排在「·」之前，按顺序切会把
                // 它们当成左边内容丢掉，分式就没括号了。
                val leftSrc = rawTexts.filter { it.text != "·" && it.x < dotT.x }
                val rightSrc = rawTexts.filter { it.text == "·" || it.x >= dotT.x }
                val x0 = leftSrc.minOf { it.x }
                val out = ArrayList<RawText>()
                // 拉丁字母经验字宽（Times 量级，相对字高）：一律按 0.48 字高推进会把 Vehicle 撑成
                // "V e h i c l e" 那种散字，实测用户判「什么鬼东西」就包含这种。窄字母单独给窄值。
                val cwF: (Char) -> Double = { c ->
                    when (c) {
                        ' ' -> 0.28
                        'i', 'l', 'j', '.', ',', ';', ':', '!', '|' -> 0.26
                        '(', ')' -> 0.38
                        't', 'f', '-', '_', '·', '/', '[', ']' -> 0.32
                        'm', 'w' -> 0.82
                        'M', 'W' -> 0.9
                        'I' -> 0.34
                        'E', 'F', 'L', 'J' -> 0.52
                        in 'A'..'Z' -> 0.7
                        else -> 0.5
                    }
                }
                val fsT: (RawText) -> Double = { t -> if (t.fh > 0) t.fh else bodyFs }
                val widT: (RawText) -> Double = { t -> t.text.sumOf { cwF(it) } * fsT(t) }
                // 字距上限取「后面最近的不动元素」，点号不参与（它紧跟本组，可以挪）：实测
                // f2 括号在 1882、点号在 1630，硬算会把这一组撑过括号、点号被挤到括号里面去。
                val nextX = rawTexts.filter { it !in leftSrc && it.text != "·" }.minOfOrNull { it.x } ?: dotT.x
                // 左组按「词」成条输出，不逐字符：字符级推进全靠估算字宽，估窄了 h+i、t+i 就粘成一坨
                // （用户圈的「Vehidest」「Utlisation」就是这个）；整词交给字体自己的字距，只在词之间估算。
                val segL = ArrayList<Pair<String, Boolean>>()
                run {
                    val bu = StringBuilder()
                    for (ch in p.left) {
                        if (ch == '_') {
                            if (bu.isNotEmpty()) { segL.add(bu.toString() to false); bu.setLength(0) }
                            segL.add("_" to true)
                        } else bu.append(ch)
                    }
                    if (bu.isNotEmpty()) segL.add(bu.toString() to false)
                }
                val wL = segL.map { it.first.sumOf { c -> cwF(c) } * bodyFs + bodyFs * 0.08 }
                val sumL = wL.sum()
                val availL = nextX - x0 - bodyFs * 0.2
                val kL = if (sumL > availL && availL > 0) availL / sumL else 1.0
                var lx = x0
                for (i in segL.indices) {
                    // 下划线沉到基线下方（标准里它就在基线下面，是 MathType 的下角标占位）。
                    out.add(RawText(lx, if (segL[i].second) dotT.y + bodyFs * 0.3 else dotT.y, 0, dotT.color,
                        segL[i].first, bodyFs, 0, true))
                    lx += wL[i] * kL
                }
                // 点号贴着左组放，但两侧各让出 0.25 字高：实测它和左组的「)」只差一点，
                // 括号墨迹（比估算宽）直接把它糊住，用户读成「）和中间的点粘在一起」。
                val dotX = minOf(maxOf(dotT.x, lx + bodyFs * 0.25), nextX - bodyFs * 0.25)
                // 「·」右边那坨（分式）：文件按 TA_CENTER 记字符串，锚点是**字的中心**，
                // 拿它当左边缘收括号就会把括号画进分子里（实测左大括号正好压在 Emissions 中间）。
                // 先统一换成左对齐锚点，再按 x 接龙：大括号是锚点不动，内容不许压在括号或前一条
                // 文字的墨迹上；分子/分母本来就上下错开，横向接龙不会把它们并成一行。
                val right = ArrayList<RawText>()
                for (t in rightSrc) {
                    if (t.text == "·") right.add(RawText(dotX, t.y, t.line, t.color, t.text, t.fh, t.align, t.base))
                    else {
                        val le = when (t.align) { 1 -> t.x - widT(t) / 2; 2 -> t.x - widT(t); else -> t.x }
                        right.add(RawText(le, t.y, t.line, t.color, t.text, t.fh, 0, t.base))
                    }
                }
                val inner = right.filter { it.text != "·" && it.text != "(" && it.text != ")" }
                // 文件把两个词连成一条「VehiclesUtilisation」时，括号之间其实什么都没写，按 MTEF 补。
                if (p.right.isNotEmpty() && inner.isEmpty()) {
                    val op = right.filter { it.text == "(" && it.fh >= bigFs }.minByOrNull { it.x }
                    val cl = right.filter { it.text == ")" && it.fh >= bigFs }.maxByOrNull { it.x }
                    if (op != null && cl != null && cl.x > op.x) {
                        // 同样是整词一条（词内间距交给字体自己的字距），词放不下时收字号而不是收字距，
                        // 免得把「Utilisation」排成「Utlisation」那种粘连。
                        val sx = op.x + bigFs * 0.4
                        val wR = p.right.sumOf { cwF(it) } * bodyFs + bodyFs * 0.08
                        val kR = if (wR > 0) minOf(1.0, maxOf(0.45, (cl.x - sx) / wR)) else 1.0
                        right.add(RawText(sx, dotT.y, 0, dotT.color, p.right, bodyFs * kR, 0, true))
                    }
                }
                val moved = ArrayList<RawText>()
                var anchor = -Double.MAX_VALUE
                // 接龙顺序按「读序」而不是纯 x：实测分子换成左边缘后落在 1989，比大左括号（2656）
                // 还靠左，按 x 排会让括号失去锚点身份、括号照样压在分子上。标准里括号在内容外侧，
                // 所以固定：大左括号 -> 内容 -> 大右括号。
                val bigO = right.filter { it.text == "(" && it.fh >= bigFs }.sortedBy { it.x }
                val bigC = right.filter { it.text == ")" && it.fh >= bigFs }.sortedBy { it.x }
                val plain = right.filter { it.text != "·" && it !in bigO && it !in bigC }.sortedBy { it.x }
                for (t in listOfNotNull(right.firstOrNull { it.text == "·" }) + bigO + plain + bigC) {
                    if (t.text == "·") {
                        // 点号也要占位：实测 f2 点号在 1829、大左括号在 1882，只差 53 单位（约 3.5px），
                        // 两个符号直接糊成一个墨团，看不清是乘号。它后面的元素至少让出 0.3 个字高。
                        moved.add(t)
                        anchor = maxOf(anchor, t.x + bodyFs * 0.30)
                        continue
                    }
                    val fhT = fsT(t)
                    if ((t.text == "(" || t.text == ")") && t.fh >= bigFs) {
                        val xx = if (t.text == ")") { if (t.x < anchor) anchor + bigFs * 0.12 else t.x }
                                 else maxOf(t.x, anchor)
                        moved.add(RawText(xx, t.y, t.line, t.color, t.text, t.fh, t.align, t.base))
                        anchor = maxOf(anchor, xx + fhT * 0.3)
                    } else {
                        val xx = if (t.x < anchor) anchor else t.x
                        moved.add(RawText(xx, t.y, t.line, t.color, t.text, t.fh, t.align, t.base))
                        anchor = maxOf(anchor, xx + widT(t) + fhT * 0.05)
                    }
                }
                out.addAll(moved)
                rawTexts.clear(); rawTexts.addAll(out)
                // 重排后的列表本身就是按宽度顺序推进排好的，不能再走一遍「同排推进」：实测那样
                // 会把已排好的括号和点号再推一次，点号被推进括号里面。
                mtefRebuilt = true
            }
        }
        if (drawn == 0 && rawTexts.isEmpty()) {
            // 解析走通了但一条都没画：实测 23884 有 3 个 164/168 字节的 WMF 只写了画布设置
            // （SET*/ESCAPE）就 EOF 了。这种要回「没内容」，不能报成「本机还不能画」骗人。
            val empty = Out("", skipped, 0)
            return empty
        }
            // 文字锚点也要算进画幅（它们不画进 svg 了，但 HTML 覆盖层要靠这个坐标系定位）。
            for (t in rawTexts) {
                if (t.x < minMax[0]) minMax[0] = t.x
                if (t.y < minMax[1]) minMax[1] = t.y
                if (t.x > minMax[2]) minMax[2] = t.x
                if (t.y > minMax[3]) minMax[3] = t.y
                if (t.fh > 0) {
                    // 只按锚点收边会把「字本身的高度」漏掉；但锚点在哪条线要看文件说的：
                    // TA_BASELINE 时基线在锚点，字身往上约占 0.8 个字高、往下约 0.25；
                    // 一律按 y+字高 往下收，实测把公式画幅从 730 单位撑到 1330（文件自己声明的
                    // 视口只有 5120x832），整幅被纵向拉扁、公式还压到正文行上。
                    val top = if (t.base) t.y - t.fh * 0.8 else t.y
                    val bot = if (t.base) t.y + t.fh * 0.25 else t.y + t.fh
                    if (top < minMax[1]) minMax[1] = top
                    if (bot > minMax[3]) minMax[3] = bot
                }
            }
        var x0 = minMax[0]; var y0 = minMax[1]
        var w = minMax[2] - x0; var h = minMax[3] - y0
        if (!(w.isFinite() && h.isFinite()) || w <= 0 || h <= 0) { x0 = 0.0; y0 = 0.0; w = 400.0; h = 300.0 }
        // 文字只按锚点记进 minMax，字宽会越过右边；viewBox 不留边就会被 svg 视口切掉半个词
        // （实测页 16 右边 "Transport 22%" 被切）。留 5% 边（还要容下 HTML 覆盖层的字宽）。
        val mx = w * 0.05; val my = h * 0.05
        x0 -= mx; y0 -= my; w += mx * 2; h += my * 2
        // 字号优先用图元自带的 lfHeight；没有字体记录（实测 23884 的图表标签就是）才退回
        // 「画幅短边/30」这个量级估算。
        val fsOf = { t: RawText -> if (t.fh > 0) t.fh else (if (w < h) w else h) / 30.0 }
        // 文字先按文件声明的对齐摆，再把**同一基线行里互相压字**的往后顺：实测公式图元里
        // 「(_)」(x=52) 和「Vehiclekms」(x=154) 的锚点本身就重叠（后者宽约 1900 单位），
        // 不管按左还是按中都糊成一团——MathType 是靠字宽推进定位的，本机没有字宽表，
        // 只能按「后一条接在前一条右边」补这一层。本来就不重叠的一律不动
        // （分式那对大括号的间距是对的，不能被挪走）。
        val est = rawTexts.map { t ->
            val fsT = fsOf(t)
            val wid = t.text.length * fsT * 0.5
            val left = when (t.align) {
                1 -> t.x - wid / 2
                2 -> t.x - wid
                else -> t.x
            }
            doubleArrayOf(left, wid)
        }
        val rows = HashMap<Int, ArrayList<Int>>()
        var rowId = -1
        var prevY = -Double.MAX_VALUE
        var prevFs = 1.0
        for (i in rawTexts.indices.sortedBy { rawTexts[it].y }) {
            val fsI = fsOf(rawTexts[i])
            // 同一行 = 基线差不超过 0.15 个字高。阈值不能宽：实测分式的分子(Emissions,y=410)
            // 与中段(y=512)只差 102 单位（字高 384），按半个字高归组会把整个公式并成一行、
            // 连本来就排对了的乘号都被推走。
            if (rowId < 0 || rawTexts[i].y - prevY > 0.15 * maxOf(fsI, prevFs)) rowId++
            rows.getOrPut(rowId) { ArrayList() }.add(i)
            prevY = rawTexts[i].y; prevFs = fsI
        }
        val shift = DoubleArray(rawTexts.size)
        // 大定界符（字号明显大于正文的括号）不参与推进：实测文件把左括号记在 x=2656、分子从
        // 2826 开始（本来就是括号在内容外侧 ✓），但它和正文被归到同一行后，被「推进」推到
        // 2923，反而压住了分子第一个字母。它的位置是有几何意义的，只能当不动的锚点。
        val minFs = rawTexts.map { fsOf(it) }.filter { it > 0 }.minOrNull() ?: 1.0
        val fixed = BooleanArray(rawTexts.size) { i ->
            val t = rawTexts[i]
            (t.text == "(" || t.text == ")") && fsOf(t) > minFs * 1.05
        }
        if (!mtefRebuilt) for ((_, idx) in rows) {
            var right = -Double.MAX_VALUE
            for (i in idx.sortedBy { est[it][0] }) {
                val left = est[i][0] + shift[i]
                if (!fixed[i] && left < right) shift[i] += right - left
                right = est[i][0] + shift[i] + est[i][1]
            }
        }
        val txtList = rawTexts.mapIndexed { i, t ->
            val fs = fsOf(t)
            Txt(t.x + shift[i], t.y + t.line * fs * 1.25, fs, t.color, t.text, t.align, t.base)
        }
        // 整幅放大到 1000 量级再输出：图形坐标/线宽都同比；文字不在 svg 里，交给 HTML 层。
        val K = 1000.0
        val out = Out("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 ${n(w * K)} ${n(h * K)}\" " +
            "width=\"100%\" height=\"100%\" preserveAspectRatio=\"none\">" +
            "<g transform=\"scale($K) translate(${n(-x0)} ${n(-y0)})\">" +
            // 画布底色不再合成白块：图元盖在正文上时，白底会把上一行字的下半截糊掉
            // （实测 t.ppt 第 24 页两个公式的位置和正文有重叠，WPS 那边字是完整的）。
            body.toString().replace("%SW%", n(maxOf(w, h) / 1500.0)) + "</g></svg>", skipped, drawn,
            txtList,
            doubleArrayOf(x0, y0, w, h))
        return out
    }

    /**
     * Symbol 字体的高位字位换成它本来的符号：按 ISO-8859-1 解出来 0xB4 是尖音符，
     * 但 Symbol 编码里那格是居中点（公式中间的乘号），不换就会显示成错误的字符——
     * 实测 t.ppt 第 24 页两个公式之间那个点就是这条（更早还被按 16 位读成乱码）。
     */
    private fun symbolize(s: String): String = buildString(s.length) {
        for (ch in s) append(
            when (ch.code) {
                0xB4 -> '·'
                0xB7 -> '•'
                0xD7 -> '×'
                0xF7 -> '÷'
                0xB1 -> '±'
                else -> ch
            }
        )
    }

    /** 解出来的串要「像话」才算数：非空、没有裸控制符、长度合理（拿乱码当文字画比不画更糟）。 */
    private fun readable(s: String): Boolean =
        s.isNotEmpty() && s.length <= 512 && s.none { it != '\n' && it.code < 0x20 } &&
            s.any { it.isLetterOrDigit() || '\u4E00' <= it && it <= '\u9FFF' }

    private fun str(d: ByteArray, at: Int, cnt: Int, wide: Boolean): String {
        if (at < 0 || at >= d.size || cnt <= 0 || cnt > 4096) return ""
        return if (wide) {
            val n = cnt * 2
            if (at + n > d.size) "" else String(d, at, n, Charsets.UTF_16LE)
        } else {
            if (at + cnt > d.size) "" else String(d, at, cnt, Charsets.ISO_8859_1)
        }
    }

    private fun Int.signed16(): Int = if (this > 0x7FFF) this - 0x10000 else this
    /** 绝对差。原来写成 `else a`（漏减 b），11 磅的标记被算成 106 磅——洋红巨椭圆的真凶。 */
    private fun dif(a: Double, b: Double): Double = if (a < b) b - a else a - b
    private fun Double.round1(): String = String.format(Locale.US, "%.1f", this)
    private fun esc(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    /** COLORREF 是 0x00BBGGRR，CSS 要 RRGGBB——不换位就是红蓝互换（实测饼图配色整张偏色）。 */
    private fun hex(v: Int): String {
        val r = v and 0xFF; val g = (v ushr 8) and 0xFF; val b = (v ushr 16) and 0xFF
        return "#%02X%02X%02X".format(r, g, b)
    }

    private class Pen(val color: Int, val width: Int, val none: Boolean = false)
    private object FontObj
    private class Brush(val style: Int, val color: Int)

    private fun u16(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 2 > b.size) 0 else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 4 > b.size) 0
        else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
}
