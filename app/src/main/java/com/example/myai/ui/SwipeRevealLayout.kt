package com.example.myai.ui

import android.animation.ObjectAnimator
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * 列表项左滑露出右侧操作按钮的容器（微信/系统列表那种习惯）。
 *
 * 使用约定（见 item_local_model.xml）：
 *  - 第 1 个子 View 是藏在右侧的操作按钮（如「删除」），宽度固定，高度由本控件拉到整行；
 *  - 第 2 个子 View 是正常显示的内容，必须有**不透明背景**，否则按钮会透出来。
 *  - 顺序不能反：按钮先画在下层，内容后画盖住它，左滑时内容让开才露出按钮。
 *
 * 只处理水平拖动，竖直方向的手势仍交给外层 RecyclerView。
 */
class SwipeRevealLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private var actionView: View? = null
    private var contentView: View? = null
    private var actionWidth = 0
    private var opened = false

    private var downX = 0f
    private var downY = 0f
    private var startTranslation = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    /** 打开时回调，用于关闭同一列表里的其它项 */
    var onOpenedListener: ((SwipeRevealLayout) -> Unit)? = null

    override fun onFinishInflate() {
        super.onFinishInflate()
        // 按钮必须排在前面（先画、在下层），内容后画才能把它盖住；否则按钮会一直露在右边
        if (childCount >= 2) {
            actionView = getChildAt(0)
            contentView = getChildAt(1)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        // 按钮宽度以 layoutParams 为准：match_parent 高度在 wrap_content 父容器下会把 measure 值带偏
        val lpWidth = actionView?.layoutParams?.width ?: 0
        actionWidth = if (lpWidth > 0) lpWidth else (actionView?.measuredWidth ?: 0)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        contentView?.layout(0, 0, w, h)
        // 手动铺满整行高度：XML 里写 match_parent 在 wrap_content 父容器下会被压成 0
        actionView?.layout(w - actionWidth, 0, w, h)
    }

    /** 收起（列表复用时必须调用，否则滑开状态会被带到别的行上） */
    fun close() {
        opened = false
        contentView?.let { c ->
            if (c.translationX != 0f) {
                ObjectAnimator.ofFloat(c, "translationX", c.translationX, 0f).setDuration(150).start()
            }
        }
    }

    fun isOpened(): Boolean = opened

    private fun settle(open: Boolean) {
        opened = open
        val c = contentView ?: return
        ObjectAnimator.ofFloat(c, "translationX", c.translationX, if (open) -actionWidth.toFloat() else 0f)
            .setDuration(150)
            .start()
        if (open) onOpenedListener?.invoke(this)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                startTranslation = contentView?.translationX ?: 0f
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                // 收起态只认左滑；已展开时只认右滑，避免把上下滚动列表的动作吃掉
                val along = if (startTranslation < -0.5f) dx > 0 else dx < 0
                if (along && abs(dx) > slop && abs(dx) > abs(dy) * 1.2f) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val c = contentView ?: return super.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                c.translationX = (startTranslation + dx).coerceIn(-actionWidth.toFloat(), 0f)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                settle(c.translationX < -actionWidth * 0.5f)
                return true
            }
        }
        return super.onTouchEvent(ev)
    }
}