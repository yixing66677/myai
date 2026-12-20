package com.example.myai.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max

/**
 * 竖向容器：[collapseLines] > 0 且未展开时，把内容精确截断到「前 [collapseLines] 个整行」，
 * 绝不截半行——行位置全部来自子 TextView 的真实 Layout，非文本块（代码/媒体/工具行）按主字号折算成整行。
 * 子 View 仍按完整高度测量，内部 TextView 的 Layout 保持全文，文字选择/复制不受影响；仅本容器测量高度被截断，
 * 超出部分由 clipChildren 裁掉。截断发生时在最后一可见行末尾自绘省略号「…」。
 * [collapseLines] = 0 时等同普通 LinearLayout，不做任何测量改写。
 */
class CollapseLinearLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    /** 折叠态显示的行数；0 = 不折叠（全部显示）。 */
    var collapseLines: Int = 0
        set(value) { if (field != value) { field = value; requestLayout() } }

    /** 是否展开；true 时不截断。 */
    var expanded: Boolean = false
        set(value) { if (field != value) { field = value; requestLayout() } }

    /** 最近一次测量是否真的发生了截断（内容超过 [collapseLines] 行）。供外部决定三角按钮显隐。 */
    var clipped: Boolean = false
        private set

    private val ellipsizePaint: TextPaint by lazy {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = ellipsizeColor }
    }
    private var ellipsizeColor: Int = 0xFF888888.toInt()

    private class LineDesc(val bottomY: Int, val owner: TextView?, val localLine: Int, val textSizePx: Float)

    /** 截断锚点（最后一可见行），测量时缓存，绘制省略号时复用，避免每帧重复遍历。 */
    private var anchor: LineDesc? = null

    /** 已确定的真实宽度（首次 EXACTLY pass 拿到）。后续所有 pass（含 ConstraintLayout 的 AT_MOST 探测）
     *  都用它测量子 View，使子 TextView 的 Layout 始终是同一宽版，walk 行数/锚点不再逐帧在宽窄两态间跳（抽搐根因）。 */
    private var stableW = 0

    init { clipChildren = true }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        if (collapseLines > 0 && !expanded) {
            if (wMode == MeasureSpec.EXACTLY && wSize > 0) stableW = wSize
            // 用确定宽度测量子 View（首帧尚未确定时退回本次 spec）；UNSPECIFIED 高度保证内部 Layout 全文、选择可用。
            val useW = if (stableW > 0) MeasureSpec.makeMeasureSpec(stableW, MeasureSpec.EXACTLY) else widthMeasureSpec
            super.onMeasure(useW, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val clip = computeClip()
            clipped = clip != null
            setMeasuredDimension(measuredWidth, if (clip != null) clip else measuredHeight)
            return
        }
        // 关闭、展开：等同普通 LinearLayout，不做截断。
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        clipped = false
        anchor = null
        stableW = 0
    }

    /** 返回恰好 N 个整行的截断高度；总行数 <= N 或无法测量时返回 null（无需截断）。 */
    private fun computeClip(): Int? {
        val tv = firstTextView(this) ?: return noClip()
        val layout = tv.layout ?: return noClip()
        if (layout.lineCount == 0) return noClip()
        val unit = max(1, layout.getLineBottom(0) - layout.getLineTop(0))
        val out = ArrayList<LineDesc>()
        walk(this, intArrayOf(paddingTop), tv, unit, out)
        if (out.size <= collapseLines) return noClip()
        anchor = out[collapseLines - 1]
        return anchor!!.bottomY
    }

    private fun noClip(): Int? { anchor = null; return null }

    /** 深度优先、按视觉顺序收集文本行。所有 TextView 都按真实 Layout 逐行计数；非文本叶子（分隔条/代码块/媒体/工具行）
     *  不单独计行，仅凭其高度推进游标——截断/省略号落在真实文本行上，代码块等按自身完整高度参与整体截断。纯箭头不计行。 */
    private fun walk(parent: ViewGroup, cursor: IntArray, tv: TextView, unit: Int, out: MutableList<LineDesc>) {
        for (i in 0 until parent.childCount) {
            val c = parent.getChildAt(i)
            if (c.visibility != VISIBLE) continue
            val lp = c.layoutParams as? ViewGroup.MarginLayoutParams
            val top = cursor[0] + (lp?.topMargin ?: 0)
            val h = c.measuredHeight
            if (c is TextView && !isArrowOnly(c)) {
                val l = c.layout
                if (l != null && c.text.isNotEmpty()) {
                    val size = c.textSize
                    for (li in 0 until l.lineCount) out.add(LineDesc(top + l.getLineBottom(li), c, li, size))
                }
            } else if (c is ViewGroup) {
                walk(c, intArrayOf(top + c.paddingTop), tv, unit, out)
            }
            // 其它非文本叶子（分隔条/代码块/媒体）：不计数，只推进游标。
            cursor[0] = top + h + (lp?.bottomMargin ?: 0)
        }
    }

    private fun isArrowOnly(tv: TextView): Boolean {
        val t = tv.text?.toString()?.trim()
        return t == "▸" || t == "▾"
    }

    private fun firstTextView(v: View): TextView? {
        if (v is TextView && v.text.isNotEmpty() && v.layout != null && !isArrowOnly(v)) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val r = firstTextView(v.getChildAt(i))
                if (r != null) return r
            }
        }
        return null
    }

    /** 省略号颜色（跟随正文色），由外部在 bind 时设置。 */
    fun setEllipsizeColor(color: Int) {
        ellipsizeColor = color
        ellipsizePaint.color = color
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (clipped && !expanded && collapseLines > 0) {
            val a = anchor ?: return
            val owner = a.owner ?: return
            val olayout = owner.layout ?: return
            val line = a.localLine
            val text = owner.text
            if (line < 0 || line >= olayout.lineCount) return
            val start = olayout.getLineStart(line).coerceIn(0, text.length)
            val end = olayout.getLineEnd(line).coerceIn(0, text.length)
            val seg = text.subSequence(start, end)
            ellipsizePaint.textSize = a.textSizePx
            val segW = ellipsizePaint.measureText(seg.toString())
            val ellW = ellipsizePaint.measureText("…")
            val x = (owner.left + olayout.getLineLeft(line) + segW).toFloat()
            val baseline = (a.bottomY - olayout.getLineDescent(line)).toFloat()
            // 省略号贴着该行可见文本末尾；若已接近右边界则回退到行内。
            val maxRight = (width - paddingRight - ellW).toFloat()
            canvas.drawText("…", minOf(x, maxRight), baseline, ellipsizePaint)
        }
    }
}
