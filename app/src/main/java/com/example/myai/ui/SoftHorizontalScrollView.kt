package com.example.myai.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.HorizontalScrollView
import kotlin.math.abs

/**
 * 只认「明显是横向」的手势才拦：手指带一点斜就会横着走，上下滑会被它抢掉的毛病就是原版 HorizontalScrollView 的行为。
 * 放进竖向 ScrollView 时，竖向手势一律不拦，交给外层滚。
 */
class SoftHorizontalScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.horizontalScrollViewStyle
) : HorizontalScrollView(context, attrs, defStyleAttr) {

    private var downX = 0f
    private var downY = 0f
    private val slop by lazy { android.view.ViewConfiguration.get(context).scaledTouchSlop * 2f }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(ev.x - downX)
                val dy = abs(ev.y - downY)
                // 竖向占优、或者位移太小：不拦，让外层 ScrollView / 子控件自己处理
                if (dy >= dx) return false
                if (dx < slop) return false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }
}
