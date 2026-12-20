package com.example.myai.widget

import android.content.Context
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.widget.HorizontalScrollView

/**
 * 代码块横向滚动容器：在手势层区分三种意图，互不干扰——
 *  - 轻点（无移动、未长按）→ [onTap]：进入全屏代码查看器；
 *  - 按住不动到长按阈值 → [onLongPressContent]：拉起自绘「选取文字」浮层（绕开 MTK/ColorOS 原生选择崩溃）；
 *  - 横向拖动 → 交回 [HorizontalScrollView] 原生滚动；纵向拖动 → 父列表滚动（本 view 收到 CANCEL，既不点也不选）。
 *
 * 为什么不用普通 View.OnClickListener + textIsSelectable：可被选中的 TextView 会吞掉单击，而单击监听又拦不住长按，
 * 二者无法在同一控件上干净共存。这里集中到一个 GestureDetector，单击与长按互斥（[longPressFired] 抑制长按后的误触单击）。
 */
class CodeBlockScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : HorizontalScrollView(context, attrs) {

    /** 轻点（进入全屏）。null 时不响应。 */
    var onTap: (() -> Unit)? = null

    /** 长按（在传入的屏幕坐标处拉起文字选择）。null 时不响应。 */
    var onLongPressContent: ((rawX: Int, rawY: Int) -> Unit)? = null

    private var longPressFired = false

    private val gesture = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { longPressFired = false; return true }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!longPressFired) onTap?.invoke()
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            longPressFired = true
            onLongPressContent?.invoke(e.rawX.toInt(), e.rawY.toInt())
        }
    })

    init { isClickable = true }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        // 先把事件喂给手势检测器观察 tap/longPress，再交回父类处理横向滚动；返回值以父类为准，保证滚动正常。
        gesture.onTouchEvent(ev)
        return super.onTouchEvent(ev)
    }
}
