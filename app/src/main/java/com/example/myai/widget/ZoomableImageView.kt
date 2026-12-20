package com.example.myai.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.util.AttributeSet
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.min

/**
 * 可双指缩放 / 拖拽 / 双击的图片视图（Matrix 方案）。
 * 规则：最小=适配全屏（fit），最大=fit 的 8 倍；缩小到贴边后保持居中、不允许出现黑边空隙；
 * 放大后可四向拖动，边界钳制不让图片拉出视口。双击在 fit 与 2.5x 间切换。
 * 用于全屏查看器，挂在 Dialog 自身 content 上（遵循 MTK/ColorOS 全屏 Dialog 防 EGL 崩溃约束）。
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : AppCompatImageView(context, attrs, defStyle) {

    private val matrixValues = Matrix()

    private var minScale = 1f
    private var maxScale = 8f
    private var fitScale = 1f

    private var canScrollHorizontally = false
    private var canScrollVertically = false

    private val scaleDetector: ScaleGestureDetector
    private val tapDetector: GestureDetector

    init {
        scaleType = ScaleType.MATRIX
        // 不设 clickable 时部分 ROM 上 ACTION_DOWN 会被判定为「无消费者」，后续多指事件直接不派发，双指捏合表现为完全没反应。
        isClickable = true
        isFocusable = true
        scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                Log.i("MyAI", "imgview 捏合开始 x${"%.2f".format(getScale(imageMatrix))}")
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                Log.i("MyAI", "imgview 捏合结束 x${"%.2f".format(getScale(imageMatrix))}")
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                // 必须取副本：imageMatrix 返回的是 ImageView 内部矩阵对象的引用，
                // 原地改完再 setImageMatrix(同一个对象) 会被判定「没变化」而跳过重绘，画面纹丝不动。
                val m = Matrix(imageMatrix)
                val currentScale = getScale(m)
                var scale = currentScale * detector.scaleFactor
                if (scale < minScale) scale = minScale
                if (scale > maxScale) scale = maxScale
                scaleBy(scale / currentScale, detector.focusX, detector.focusY, m)
                imageMatrix = m
                clamp()
                return true
            }
        })

        tapDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                val m = Matrix(imageMatrix)
                if (canScrollHorizontally) m.postTranslate(-distanceX, 0f)
                if (canScrollVertically) m.postTranslate(0f, -distanceY)
                imageMatrix = m
                clamp()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val m = Matrix(imageMatrix)
                val current = getScale(m)
                val target = if (current > fitScale * 1.1f) fitScale else fitScale * 2.5f
                scaleBy(target / current, e.x, e.y, m)
                imageMatrix = m
                clamp()
                return true
            }
        })
    }

    /** 适配图片：以 fit 比例居中显示，并据图片尺寸设定缩放上限。 */
    fun setFitDrawable() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0 || vh <= 0) {
            post { setFitDrawable() }
            return
        }
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        fitScale = min(vw / dw, vh / dh)
        minScale = fitScale
        maxScale = fitScale * 8f
        val m = Matrix()
        m.setScale(fitScale, fitScale)
        m.postTranslate((vw - dw * fitScale) / 2f, (vh - dh * fitScale) / 2f)
        imageMatrix = m
        clamp()
    }

    /** 设置位图并适配（供代码调用，Dialog 内 onLayout 完成后再 fit）。 */
    fun setImageBitmapFit(bmp: Bitmap) {
        setImageBitmap(bmp)
        post { setFitDrawable() }
    }

    /** 以视图中心为锚点按比例缩放（供 +/- 按钮使用，兼作捏合失效时的兜底）。 */
    fun zoomBy(factor: Float) {
        val m = Matrix(imageMatrix)
        val cur = getScale(m)
        val target = (cur * factor).coerceIn(minScale, maxScale)
        if (target == cur) return
        scaleBy(target / cur, width / 2f, height / 2f, m)
        imageMatrix = m
        clamp()
    }

    /** 回到「适应屏幕」。 */
    fun resetZoom() = setFitDrawable()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (drawable != null) setFitDrawable()
    }

    private fun getScale(m: Matrix): Float {
        m.getValues(valuesTmp)
        return valuesTmp[Matrix.MSCALE_X]
    }

    private val valuesTmp = FloatArray(9)

    private fun scaleBy(factor: Float, px: Float, py: Float, m: Matrix) {
        m.postScale(factor, factor, px, py)
    }

    /** 边界钳制：图片比视口小则居中，比视口大则不让任何一侧出现空白。 */
    private fun clamp() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val m = Matrix(imageMatrix)
        m.getValues(valuesTmp)
        val sx = valuesTmp[Matrix.MSCALE_X]
        val iw = d.intrinsicWidth * sx
        val ih = d.intrinsicHeight * sx
        val tx = valuesTmp[Matrix.MTRANS_X]
        val ty = valuesTmp[Matrix.MTRANS_Y]

        var dx = 0f
        var dy = 0f
        if (iw <= vw) {
            dx = (vw - iw) / 2f - tx
            canScrollHorizontally = false
        } else {
            canScrollHorizontally = true
            if (tx > 0) dx = -tx
            else if (tx + iw < vw) dx = vw - iw - tx
        }
        if (ih <= vh) {
            dy = (vh - ih) / 2f - ty
            canScrollVertically = false
        } else {
            canScrollVertically = true
            if (ty > 0) dy = -ty
            else if (ty + ih < vh) dy = vh - ih - ty
        }
        if (dx != 0f || dy != 0f) {
            m.postTranslate(dx, dy)
            imageMatrix = m
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            Log.i("MyAI", "imgview 触摸 down 于 ${width}x$height，scale=${"%.2f".format(getScale(imageMatrix))}")
        }
        // 父容器在真正多指缩放时不要拦截；否则单指滚动照常处理。
        parent?.requestDisallowInterceptTouchEvent(true)
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) tapDetector.onTouchEvent(event)
        return true
    }
}
