package com.example.myai.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * 「屏幕提问」的选区层：铺一张全屏截图，暗罩压住整屏，用户圈/拉出来的那块重新画亮。
 *
 * 三种模式：
 *  - [MODE_FULL]   不动手，整屏就是选区；
 *  - [MODE_RECT]   按住拖动拉一个矩形；
 *  - [MODE_CIRCLE] 手指自由画一笔，抬手自动闭合（圈住不规则的目标，比如一个圆形图标）。
 *
 * 抬手即回调 [onSelected]，由 Activity 接过去显示提问输入条并裁剪。
 */
class ScreenAskView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    companion object {
        const val MODE_FULL = "full"
        const val MODE_RECT = "rect"
        const val MODE_CIRCLE = "circle"
    }

    var mode: String = MODE_RECT
        set(value) {
            field = value
            resetSelection()
            invalidate()
        }

    var bitmap: Bitmap? = null
        set(value) {
            field = value
            resetSelection()
            invalidate()
        }

    /** 选区确认：矩形（视图坐标）+ 自由笔迹路径（仅圈选模式有值） */
    var onSelected: ((RectF, Path?) -> Unit)? = null

    private val dimPaint = Paint().apply { color = 0xB8000000.toInt() }
    /** 圈选轨迹：红色实线、圆头圆角，手指走到哪画到哪。 */
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xFFFF3B30.toInt()
    }

    private val selPath = Path()
    private val selRect = RectF()
    private var hasSel = false
    private var drawing = false
    private var startX = 0f
    private var startY = 0f
    private var downX = 0f
    private var downY = 0f

    private fun dp(v: Float) = v * resources.displayMetrics.density

    private fun resetSelection() {
        selPath.reset()
        selRect.setEmpty()
        hasSel = false
        drawing = false
        if (mode == MODE_FULL && width > 0 && height > 0) {
            selRect.set(0f, 0f, width.toFloat(), height.toFloat())
            hasSel = true
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (mode == MODE_FULL) {
            selRect.set(0f, 0f, w.toFloat(), h.toFloat())
            hasSel = true
        }
    }

    override fun onDraw(canvas: Canvas) {
        val bmp = bitmap ?: return
        val dst = RectF(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawBitmap(bmp, null, dst, null)
        canvas.drawRect(dst, dimPaint)

        // drawing 也要画：手指一按下就得有红线跟着走，不能等抬手才显示
        if (hasSel || drawing) {
            val free = mode == MODE_CIRCLE && !selPath.isEmpty
            canvas.save()
            if (free) canvas.clipPath(selPath) else canvas.clipRect(selRect)
            canvas.drawBitmap(bmp, null, dst, null)
            canvas.restore()

            if (free) {
                canvas.drawPath(selPath, edgePaint)
            } else if (selRect.width() > 1f || selRect.height() > 1f) {
                canvas.drawRect(selRect, edgePaint)
            }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (mode == MODE_FULL || bitmap == null) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                drawing = true
                hasSel = false
                downX = e.x; downY = e.y
                startX = e.x; startY = e.y
                selPath.reset()
                if (mode == MODE_CIRCLE) selPath.moveTo(e.x, e.y)
                else selRect.set(e.x, e.y, e.x, e.y)
                invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                if (!drawing) return true
                if (mode == MODE_CIRCLE) {
                    selPath.lineTo(e.x, e.y)
                } else {
                    selRect.set(
                        minOf(startX, e.x), minOf(startY, e.y),
                        maxOf(startX, e.x), maxOf(startY, e.y)
                    )
                }
                invalidate()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!drawing) return true
                drawing = false
                // 手指几乎没动 = 误触，不给选区，等用户真的画一笔
                if (Math.abs(e.x - downX) < dp(6f) && Math.abs(e.y - downY) < dp(6f)) {
                    hasSel = false
                    invalidate()
                    return true
                }
                if (mode == MODE_CIRCLE) {
                    selPath.close()
                    val b = RectF()
                    selPath.computeBounds(b, true)
                    if (b.width() < dp(8f) || b.height() < dp(8f)) {
                        hasSel = false
                        invalidate()
                        return true
                    }
                    selRect.set(b)
                } else {
                    if (selRect.width() < dp(8f) || selRect.height() < dp(8f)) {
                        hasSel = false
                        invalidate()
                        return true
                    }
                }
                hasSel = true
                invalidate()
                onSelected?.invoke(RectF(selRect), if (mode == MODE_CIRCLE) Path(selPath) else null)
            }
        }
        return true
    }
}