package com.example.myai.widget

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.appcompat.widget.AppCompatSpinner
import kotlin.math.abs

/**
 * 「仅点击展开」的下拉框：原生 Spinner 在嵌套滚动容器里，列表滑动手势偶尔会在手指未明显移动时仍走到
 * performClick 展开，造成「上下滑动列表→自动弹开下拉→误切换选项」。这里自己判定：
 *  - 手指位移超过 touchSlop 即视为滚动（[dragged]），抬起不展开，且交回父容器/默认处理滚动；
 *  - 只有位移始终在 slop 内的「干净点击」抬起时才 performClick 展开。
 * 父 ScrollView 仍能在 MOVE 时 intercept 走滚动（DOWN 不消费、不禁止拦截）。
 */
class TapOnlySpinner @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.spinnerStyle
) : AppCompatSpinner(context, attrs, defStyleAttr) {

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragged = false

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y; dragged = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragged && (abs(ev.x - downX) > slop || abs(ev.y - downY) > slop)) dragged = true
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!dragged) performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> { dragged = true; return true }
        }
        return super.onTouchEvent(ev)
    }
}
