package com.example.myai.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.example.myai.R
import kotlin.math.max
import kotlin.math.min

/**
 * 自绘「选取文字」浮层：完全绕开 Android 原生 Editor / ActionMode，也不改写目标 TextView 的文本。
 *
 * 为什么全自绘：
 *  - 原生选择工具栏/handle 是独立硬件 surface，在本机 MTK/ColorOS 上会触发 EGL_BAD_ACCESS 驱动崩溃；
 *  - 即便改用自绘，若再对 RecyclerView item 调 setText 触发重排，也会在同一帧与长按 PopupMenu 的
 *    surface 销毁相撞而崩溃。因此这里连高亮都用一个覆盖层 View 直接画出来，绝不触碰 item 文本。
 *
 * 组成（全部加进 [android.R.id.content] 这一层，零 PopupWindow）：
 *  - [HighlightView]：按 TextView 的 Layout 把 [start,end] 画成逐行圆角高亮；
 *  - 左右可拖 handle + 「复制 / 引用 / 全选 / 取消」工具条；
 *  - 选取时列表仍可上下滑动：[onScroll] 让高亮/handle/工具条跟随重算，仅当被选 TextView 滚出列表被回收才 dismiss；
 *  - 拖 handle 到列表上/下边缘自动滚动（[computeEdge]/[startEdge]）；
 *  - 用户蓝色气泡用红色高亮（[isUser]），AI 白底用蓝色。
 *
 * 生命周期由调用方持有：[start] 进入，[dismiss] 退出，[isShowing] 查询，[onScroll] 跟随列表滚动。
 */
class BubbleTextSelector(private val activity: Activity) {

    private var tv: TextView? = null
    private var overlay: FrameLayout? = null
    private var contentRoot: View? = null
    private var highlightView: HighlightView? = null
    private var start = 0
    private var end = 0
    private var startHandle: HandleView? = null
    private var endHandle: HandleView? = null
    private var toolbar: View? = null
    private var onDismissed: (() -> Unit)? = null
    private var onQuote: (String) -> Unit = {}

    /** 聊天列表：用于把高亮裁剪到可视区、以及拖 handle 到边缘时自动滚动。代码查看器等无列表场景为 null。 */
    private var list: RecyclerView? = null
    /** 用户气泡（蓝底）→ 红色高亮；否则蓝色。 */
    private var isUser = false

    // 拖动 + 边缘自动滚动状态
    private var dragging = false
    private var activeHandle: View? = null
    private var edgeDir = 0      // -1 向上滚、+1 向下滚、0 不在边缘
    private var edgeSpeed = 0    // 每帧滚动像素
    private var lastMoveX = 0f
    private var lastMoveY = 0f
    private var edgeRunnable: Runnable? = null
    /** 聊天列表场景：浮层改为触摸穿透让列表可滚动，点空白 dismiss 改由列表级手势检测器负责。 */
    private var tapListener: RecyclerView.OnItemTouchListener? = null

    val isShowing: Boolean get() = overlay != null

    /**
     * 在 tv 上、以屏幕坐标 (rawX,rawY) 命中的词为初始选区，拉起浮层。
     * [host]：浮层挂载的父容器。默认挂到 Activity 的 content；全屏查看器是独立 Dialog 窗口，
     * 须把浮层挂进该 Dialog 的 content，否则会被 Dialog 自身盖住、收不到触摸。
     * [list]：所在聊天列表（提供裁剪区与边缘自动滚动）；[isUser]：是否用户蓝色气泡（决定高亮配色）。
     */
    fun start(
        target: TextView,
        rawX: Int,
        rawY: Int,
        onQuote: (String) -> Unit = {},
        host: ViewGroup? = null,
        list: RecyclerView? = null,
        isUser: Boolean = false,
        onDismissed: () -> Unit
    ) {
        dismiss()
        this.onQuote = onQuote
        this.list = list
        this.isUser = isUser
        val text = target.text
        val layout = target.layout ?: return
        if (text.isEmpty()) return
        val loc = IntArray(2)
        target.getLocationOnScreen(loc)
        val lx = (rawX - loc[0] - target.totalPaddingLeft + target.scrollX).toFloat()
        val ly = (rawY - loc[1] - target.totalPaddingTop + target.scrollY).toFloat()
            .coerceIn(0f, (layout.height - 1).coerceAtLeast(0).toFloat())
        val line = layout.getLineForVertical(ly.toInt()).coerceIn(0, layout.lineCount - 1)
        val offset = layout.getOffsetForHorizontal(line, lx).coerceIn(0, text.length)
        var s = wordBoundary(text, offset, backward = true)
        var e = wordBoundary(text, offset, backward = false)
        if (s >= e) { // 命中在空白/标点上：退化到光标两侧最近的非空白字符
            s = offset.coerceIn(0, text.length - 1)
            e = (s + 1).coerceAtMost(text.length)
        }
        start = s
        end = e

        this.tv = target
        this.onDismissed = onDismissed

        val content = host ?: activity.findViewById<ViewGroup>(android.R.id.content) ?: run { this.tv = null; return }
        contentRoot = content
        val ov = FrameLayout(activity)
        overlay = ov
        if (list != null) {
            // 聊天列表：浮层保持"不可点击"，触摸穿透到下层 RecyclerView → 选取时仍可上下滚动；
            // 点空白处 dismiss 改由列表级 OnItemTouchListener 的单击手势负责（不消费事件，不影响滚动）。
            val gd = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true
                override fun onSingleTapUp(e: MotionEvent): Boolean { dismiss(); return true }
            })
            val tl = object : RecyclerView.OnItemTouchListener {
                override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                    gd.onTouchEvent(e)
                    return false // 不拦截：让列表照常滚动，本检测器只观察单击
                }
                override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {}
                override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
            }
            list.addOnItemTouchListener(tl)
            tapListener = tl
        } else {
            // 全屏代码查看器等无列表场景：沿用整屏浮层吞点击 → 点任意处 dismiss。
            ov.isClickable = true
            ov.setOnClickListener { dismiss() }
        }

        highlightView = HighlightView(activity).also { ov.addView(it) }
        startHandle = HandleView(activity, isEnd = false).also { installHandle(it) }
        endHandle = HandleView(activity, isEnd = true).also { installHandle(it) }
        toolbar = buildToolbar().also { ov.addView(it) }

        content.addView(ov, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        placeDecorations()
        // overlay 这一帧才有正确尺寸（工具栏需要 ov.width 做边界夹取），再补摆一次。
        ov.post { if (isShowing) placeDecorations() }
    }

    /**
     * 列表滚动时由调用方触发：让高亮/handle/工具条跟随 TextView 的新位置重算。
     * 仅当被选 TextView 已脱离窗口（滚出列表被回收）才自动取消，避免选择态残留。
     */
    fun onScroll() {
        if (!isShowing) return
        val target = tv ?: return
        if (!target.isAttachedToWindow) { dismiss(); return }
        highlightView?.invalidate()
        placeDecorations()
    }

    private fun installHandle(handle: HandleView) {
        val ov = overlay ?: return
        handle.setOnTouchListener(DragTouchListener(handle))
        ov.addView(handle)
    }

    private fun buildToolbar(): View {
        val dp = activity.resources.displayMetrics.density
        fun px(v: Float) = (v * dp).toInt()
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_selection_toolbar)
            setPadding(px(4f), 0, px(4f), 0)
            isClickable = true // 工具栏本身吞掉点击，避免冒泡到 overlay 触发 dismiss
        }
        val actions = listOf(
            "复制" to { copySelection() },
            "引用" to { quoteSelection() },
            "全选" to { selectAll() },
            "取消" to { dismiss() },
        )
        for ((label, onClick) in actions) {
            val tvBtn = TextView(activity).apply {
                text = label
                textSize = 14f
                setTextColor(ContextCompatColor(R.color.ai_text))
                val padH = px(14f)
                setPadding(padH, px(10f), padH, px(10f))
                isClickable = true
                setOnClickListener { onClick() }
            }
            bar.addView(tvBtn)
        }
        return bar
    }

    fun dismiss() {
        stopEdge()
        dragging = false
        activeHandle = null
        tapListener?.let { list?.removeOnItemTouchListener(it) }
        tapListener = null
        overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        overlay = null
        contentRoot = null
        highlightView = null
        startHandle = null
        endHandle = null
        toolbar = null
        list = null
        val cb = onDismissed
        tv = null
        onDismissed = null
        cb?.invoke()
    }

    private fun selectAll() {
        val text = tv?.text ?: return
        start = 0
        end = text.length
        highlightView?.invalidate()
        placeDecorations()
    }

    private fun copySelection() {
        val target = tv ?: return
        val text = target.text
        val lo = min(start, end)
        val hi = max(start, end)
        if (lo >= hi || hi > text.length) return
        val picked = text.subSequence(lo, hi).toString()
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("chat", picked))
        Toast.makeText(activity, "已复制", Toast.LENGTH_SHORT).show()
        dismiss()
    }

    /** 把选中文本交给调用方（插入输入框），随后收起浮层。 */
    private fun quoteSelection() {
        val target = tv ?: return
        val text = target.text
        val lo = min(start, end)
        val hi = max(start, end)
        if (lo >= hi || hi > text.length) { dismiss(); return }
        onQuote(text.subSequence(lo, hi).toString())
        dismiss()
    }

    /** 依据当前 [start]/[end] 与 TextView 的 Layout，把 handle 与工具栏摆到正确位置。 */
    private fun placeDecorations() {
        val target = tv ?: return
        val ov = overlay ?: return
        val layout = target.layout ?: return
        // 用已布局好的 content 作为坐标原点（overlay 刚 addView 时尺寸为 0，不能用它取 origin）。
        val origin = contentRoot ?: ov
        val contentLoc = IntArray(2)
        origin.getLocationOnScreen(contentLoc)
        val tvLoc = IntArray(2)
        target.getLocationOnScreen(tvLoc)

        val dp = activity.resources.displayMetrics.density
        fun toRelX(screenX: Int) = screenX - contentLoc[0]
        fun toRelY(screenY: Int) = screenY - contentLoc[1]

        // 两个 handle 各自独立停在 [start]/[end] 偏移处（可互相越过）；高亮/复制范围取二者 min..max。
        fun geom(off: Int): IntArray { // [x, top, bottom] 屏幕坐标
            val len = target.text.length
            val line = layout.getLineForOffset(off.coerceIn(0, max(0, len - 1))).coerceIn(0, layout.lineCount - 1)
            val x = tvLoc[0] + target.totalPaddingLeft + layout.getPrimaryHorizontal(off).toInt()
            val top = tvLoc[1] + target.totalPaddingTop + layout.getLineTop(line)
            val bottom = tvLoc[1] + target.totalPaddingTop + layout.getLineBottom(line)
            return intArrayOf(x, top, bottom)
        }
        val sg = geom(start)
        val eg = geom(end)

        layoutHandle(startHandle, layoutParams(ov), toRelX(sg[0]), toRelY(sg[2]), sg[2] - sg[1])
        layoutHandle(endHandle, layoutParams(ov), toRelX(eg[0]), toRelY(eg[2]), eg[2] - eg[1])

        highlightView?.invalidate()

        // 工具栏：默认在选区最上行上方居中；空间不足则放到最末行下方；再纵向夹到列表可视区，滚动时不跑出顶/底栏。
        toolbar?.let { bar ->
            bar.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val bw = bar.measuredWidth
            val bh = bar.measuredHeight
            val ovWidth = if (ov.width > 0) ov.width else origin.width
            val midX = (toRelX(sg[0]) + toRelX(eg[0])) / 2
            val maxLeft = ovWidth - bw
            val left = (midX - bw / 2).coerceIn((8 * dp).toInt(), max((8 * dp).toInt(), maxLeft - (8 * dp).toInt()))
            val topY = min(sg[1], eg[1])
            val bottomY = max(sg[2], eg[2])
            val aboveY = toRelY(topY) - bh - (8 * dp).toInt()
            var top = if (aboveY >= 0) aboveY else toRelY(bottomY) + (8 * dp).toInt()
            list?.let { rv ->
                val rl = IntArray(2)
                rv.getLocationOnScreen(rl)
                val minTop = (rl[1] - contentLoc[1]) + (8 * dp).toInt()
                val maxTop = (rl[1] - contentLoc[1]) + rv.height - bh - (8 * dp).toInt()
                top = top.coerceIn(minTop, max(maxTop, minTop))
            }
            val lp = layoutParams(ov)
            lp.width = bw
            lp.height = bh
            lp.leftMargin = left
            lp.topMargin = top
            bar.layoutParams = lp
        }
    }

    private fun layoutParams(ov: FrameLayout) = FrameLayout.LayoutParams(0, 0)

    private fun layoutHandle(handle: HandleView?, lp: FrameLayout.LayoutParams, relX: Int, relBottom: Int, lineHeight: Int) {
        if (handle == null) return
        val dp = activity.resources.displayMetrics.density
        val w = (32 * dp).toInt()
        val h = max((28 * dp).toInt(), lineHeight + (12 * dp).toInt())
        lp.width = w
        lp.height = h
        lp.gravity = Gravity.START or Gravity.TOP
        lp.leftMargin = relX - w / 2
        lp.topMargin = relBottom - h + (4 * dp).toInt()
        handle.layoutParams = lp
        handle.invalidate()
    }

    /** 用屏幕坐标 (rawX,rawY) 把 [handle] 对应的端点偏移更新到命中处（各走各的，允许越过对方）。 */
    private fun updateOffsetFrom(target: TextView, rawX: Float, rawY: Float, handle: View) {
        val layout = target.layout ?: return
        val loc = IntArray(2)
        target.getLocationOnScreen(loc)
        val lx = (rawX - loc[0] - target.totalPaddingLeft + target.scrollX)
        val ly = (rawY - loc[1] - target.totalPaddingTop + target.scrollY)
        val line = layout.getLineForVertical(ly.toInt().coerceIn(0, layout.height))
        val offset = layout.getOffsetForHorizontal(line, lx).coerceIn(0, target.text.length)
        if (handle === startHandle) start = offset else end = offset
    }

    private inner class DragTouchListener(private val handle: View) : View.OnTouchListener {
        override fun onTouch(v: View, ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = true
                    activeHandle = handle
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val target = tv ?: return true
                    lastMoveX = ev.rawX
                    lastMoveY = ev.rawY
                    updateOffsetFrom(target, ev.rawX, ev.rawY, handle)
                    computeEdge(ev.rawY)
                    highlightView?.invalidate()
                    placeDecorations()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    dragging = false
                    stopEdge()
                    val target = tv ?: return true
                    updateOffsetFrom(target, ev.rawX, ev.rawY, handle)
                    highlightView?.invalidate()
                    placeDecorations()
                    v.performClick()
                    return true
                }
            }
            return false
        }
    }

    /** 手指靠近列表顶/底边缘时设置滚动方向与速度，并启动逐帧自动滚动；离开边缘则停止。 */
    private fun computeEdge(rawY: Float) {
        val rv = list ?: return
        val loc = IntArray(2)
        rv.getLocationOnScreen(loc)
        val top = loc[1].toFloat()
        val bottom = (loc[1] + rv.height).toFloat()
        val dp = activity.resources.displayMetrics.density
        val zone = 72f * dp
        val base = 8f * dp
        val extra = 26f * dp
        when {
            rawY < top + zone -> {
                edgeDir = -1
                edgeSpeed = (base + (top + zone - rawY) / zone * extra).toInt()
            }
            rawY > bottom - zone -> {
                edgeDir = 1
                edgeSpeed = (base + (rawY - (bottom - zone)) / zone * extra).toInt()
            }
            else -> {
                edgeDir = 0
                stopEdge()
            }
        }
        if (edgeDir != 0) startEdge()
    }

    private fun startEdge() {
        if (edgeRunnable != null) return
        val rv = list ?: return
        val r = object : Runnable {
            override fun run() {
                if (!dragging || edgeDir == 0) { edgeRunnable = null; return }
                val target = tv ?: run { edgeRunnable = null; return }
                val handle = activeHandle ?: run { edgeRunnable = null; return }
                rv.scrollBy(0, edgeDir * edgeSpeed)
                // 列表移动后用静止的手指坐标继续把选区往该方向扩展
                updateOffsetFrom(target, lastMoveX, lastMoveY, handle)
                highlightView?.invalidate()
                placeDecorations()
                rv.postDelayed(this, 24)
            }
        }
        edgeRunnable = r
        rv.postDelayed(r, 24)
    }

    private fun stopEdge() {
        edgeDir = 0
        edgeSpeed = 0
        edgeRunnable?.let { list?.removeCallbacks(it) }
        edgeRunnable = null
    }

    private fun wordBoundary(text: CharSequence, offset: Int, backward: Boolean): Int {
        var i = offset.coerceIn(0, text.length)
        if (backward) {
            while (i > 0 && !isBoundary(text[i - 1])) i--
        } else {
            while (i < text.length && !isBoundary(text[i])) i++
        }
        return i
    }

    private fun isBoundary(c: Char): Boolean =
        c == ' ' || c == '\n' || c == '\t' || c == '　' ||
                "，。、；：！？,.;:!?".indexOf(c) >= 0

    /** 用户蓝底气泡用红色高亮才看得见；AI 白底仍用蓝色。 */
    private fun highlightColor(): Int =
        if (isUser) Color.argb(0x66, 0xFF, 0x3B, 0x30) else Color.argb(0x55, 0x00, 0x7A, 0xFF)

    private fun handleColor(): Int =
        if (isUser) Color.rgb(0xFF, 0x3B, 0x30) else ContextCompatColor(R.color.primary)

    private fun ContextCompatColor(res: Int): Int =
        androidx.core.content.ContextCompat.getColor(activity, res)

    /** 覆盖整个 content 的高亮层：按目标 TextView 的 Layout 把 [start,end] 画成逐行圆角矩形。 */
    private inner class HighlightView(ctx: Context) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = highlightColor()
            style = Paint.Style.FILL
        }
        private val rect = RectF()
        private val radius = 4f * resources.displayMetrics.density

        override fun onDraw(canvas: Canvas) {
            val target = tv ?: return
            val layout = target.layout ?: return
            val lo = min(start, end)
            val hi = max(start, end)
            if (lo >= hi) return
            val hl = IntArray(2)
            getLocationOnScreen(hl)
            // 裁剪到聊天列表可视区：滚动时文字跑到顶栏/输入栏后面，高亮不会画到栏上。
            list?.let { rv ->
                val rl = IntArray(2)
                rv.getLocationOnScreen(rl)
                canvas.clipRect(
                    (rl[0] - hl[0]).toFloat(), (rl[1] - hl[1]).toFloat(),
                    (rl[0] - hl[0] + rv.width).toFloat(), (rl[1] - hl[1] + rv.height).toFloat()
                )
            }
            val tvl = IntArray(2)
            target.getLocationOnScreen(tvl)
            val baseX = (tvl[0] - hl[0] + target.totalPaddingLeft - target.scrollX).toFloat()
            val baseY = (tvl[1] - hl[1] + target.totalPaddingTop - target.scrollY).toFloat()

            val startLine = layout.getLineForOffset(lo)
            val endLine = layout.getLineForOffset(max(lo, hi - 1))
            for (line in startLine..endLine) {
                val left = if (line == startLine) layout.getPrimaryHorizontal(lo) else layout.getLineLeft(line)
                val right = if (line == endLine) layout.getPrimaryHorizontal(hi) else layout.getLineRight(line)
                val l = min(left, right)
                val r = max(left, right)
                if (r - l < 0.5f) continue
                rect.set(
                    baseX + l,
                    baseY + layout.getLineTop(line),
                    baseX + r,
                    baseY + layout.getLineBottom(line)
                )
                canvas.drawRoundRect(rect, radius, radius, paint)
            }
        }
    }

    /**
     * 选区 handle：只画一根加粗竖线（不再画末端圆点）。
     * 控件本身仍是 32dp 宽、高度至少 28dp（见 layoutHandle），所以视觉变小、拖拽热区一点没少。
     */
    private inner class HandleView(ctx: Context, private val isEnd: Boolean) : View(ctx) {

        private val stemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = handleColor()
            style = Paint.Style.STROKE
            strokeWidth = 4f * resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val pad = 4f * resources.displayMetrics.density
            // 竖线贯穿整个控件高度，末端落在选区行底（控件底部再往下 4dp 的锚点处），看起来就是一根光标
            canvas.drawLine(cx, pad, cx, height - pad, stemPaint)
        }
    }
}
