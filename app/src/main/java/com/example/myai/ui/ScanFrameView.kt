package com.example.myai.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator

/** 扫一扫的取景框：四角高亮 + 上下往复的扫描线，纯绘制，不依赖图片资源。 */
class ScanFrameView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = value * density

    private val cornerLen = dp(26f)
    private val stroke = dp(3f)

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#007AFF")
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#66007AFF")
    }

    private var progress = 0f

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1800
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { anim ->
            progress = anim.animatedValue as Float
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animator.isStarted) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return

        val w = width.toFloat()
        val h = height.toFloat()
        val inset = stroke / 2f
        val c = cornerLen

        // 左上
        canvas.drawLine(inset, inset + c, inset, inset, cornerPaint)
        canvas.drawLine(inset, inset, inset + c, inset, cornerPaint)
        // 右上
        canvas.drawLine(w - inset - c, inset, w - inset, inset, cornerPaint)
        canvas.drawLine(w - inset, inset, w - inset, inset + c, cornerPaint)
        // 左下
        canvas.drawLine(inset, h - inset - c, inset, h - inset, cornerPaint)
        canvas.drawLine(inset, h - inset, inset + c, h - inset, cornerPaint)
        // 右下
        canvas.drawLine(w - inset - c, h - inset, w - inset, h - inset, cornerPaint)
        canvas.drawLine(w - inset, h - inset, w - inset, h - inset - c, cornerPaint)

        // 扫描线
        val y = inset + (h - 2 * inset) * progress
        canvas.drawRect(inset + dp(6f), y - dp(1.2f), w - inset - dp(6f), y + dp(1.2f), linePaint)
    }
}