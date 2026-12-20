package com.example.myai.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * 顶部上下文用量圆环：一大一小圆之间构成环形——灰色为底环，红色从顶部(12点)顺时针填充到已用比例。
 * percent 取值 0f..1f；点击事件由外部设置，用于在圆环下方展开用量详情面板。
 */
class ContextRingView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    var percent: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val oval = RectF()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#BDBDBD")
        strokeWidth = 4f * density
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.RED
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val stroke = trackPaint.strokeWidth
        val cx = width / 2f
        val cy = height / 2f
        val radius = (min(width, height) - stroke) / 2f
        if (radius <= 0f) return
        oval.set(cx - radius, cy - radius, cx + radius, cy + radius)
        // 底环：整圈灰色
        canvas.drawArc(oval, 0f, 360f, false, trackPaint)
        // 进度：从顶部 -90° 起顺时针画红色弧
        val sweep = 360f * percent
        if (sweep > 0f) canvas.drawArc(oval, -90f, sweep, false, progressPaint)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = (28 * density).toInt()
        val size = resolveSize(desired, widthMeasureSpec)
        setMeasuredDimension(size, size)
    }
}
