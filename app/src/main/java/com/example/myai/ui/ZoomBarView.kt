package com.example.myai.ui

import android.animation.ValueAnimator
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 相机底部的变焦控件，照着手机相机的手感做：
 *
 * - 平时是一排档位（0.6 / 1× / 2），当前档橙色并带圆形底；
 * - 长按这排档位约 0.3 秒展开半圆刻度盘，左右拖动连续变倍；
 * - 松手约 0.7 秒后刻度盘收起；
 * - 再打开时刻度盘按当前倍率定位，所以调成 5 倍后指针就停在 5×，不会跳回 1×。
 *
 * 倍率在对数刻度上均匀分布，和系统相机一致，低倍段更细腻。
 */
class ZoomBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 倍率变化回调，主线程；调用方直接丢给 cameraControl.setZoomRatio。 */
    var onZoomChange: ((Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = value * density

    var minZoom = 1f
        private set
    var maxZoom = 1f
        private set
    var zoom = 1f
        private set

    /** 档位条上的候选；0.6 只在设备真给得到超广角时才出现 */
    private val barCandidates = floatArrayOf(0.6f, 1f, 2f, 5f, 10f)

    /** 刻度盘上标数字的候选，和手机相机那排 0.6 / 1 / 2 / 5 / 10 / 20 对齐 */
    private val dialCandidates = floatArrayOf(0.6f, 1f, 2f, 5f, 10f, 20f)

    private var barStops: List<Float> = listOf(1f)
    private var dialStops: List<Float> = listOf(1f)

    private var dialOpen = false
    private var dialAlpha = 0f
    private var dialAnim: ValueAnimator? = null

    private var downX = 0f
    /** 手指是否正按在控件上，按着的时候绝不自动收起 */
    private var touching = false
    /** 拖动用的倍率进度（0=最小，1=最大），按手指位移增量累加，允许超出 [0,1] 一点当缓冲 */
    private var accT = 0f
    private var lastX = 0f
    private var latestX = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val openRunnable = Runnable { openDial() }
    private val closeRunnable = Runnable { closeDial() }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#73000000") }
    private val dialBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#B3121212") }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B3FFFFFF")
        strokeWidth = dp(1f)
        strokeCap = Paint.Cap.ROUND
    }
    private val majorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = dp(2f)
        strokeCap = Paint.Cap.ROUND
    }
    private val pointerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFB300")
        strokeWidth = dp(3.5f)
        strokeCap = Paint.Cap.ROUND
    }

    private val dialPath = Path()
    private val dialRect = RectF()
    private val barHits = mutableListOf<Pair<RectF, Float>>()

    companion object {
        /** 刻度盘张开的角度范围（相对正上方，左右各 70°） */
        private const val SPAN = 70f
        private const val LONG_PRESS_MS = 300L
        private const val AUTO_CLOSE_MS = 1800L
    }

    // ---- 对外接口 ----

    fun configure(min: Float, max: Float, current: Float) {
        minZoom = max(0.1f, min)
        maxZoom = max(minZoom, max)
        barStops = barCandidates
            .filter { it >= minZoom - 0.05f && it <= maxZoom + 0.05f }
            .ifEmpty { listOf(1f.coerceIn(minZoom, maxZoom)) }
            .take(4)
        dialStops = dialCandidates
            .filter { it >= minZoom - 0.05f && it <= maxZoom + 0.05f }
            .ifEmpty { listOf(minZoom, maxZoom).distinct() }
        zoom = current.coerceIn(minZoom, maxZoom)
        dialOpen = false
        dialAlpha = 0f
        invalidate()
    }

    /** 外部设定（切镜头后复位用），不触发回调。 */
    fun setZoomSilently(value: Float) {
        zoom = value.coerceIn(minZoom, maxZoom)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(openRunnable)
        removeCallbacks(closeRunnable)
        dialAnim?.cancel()
        super.onDetachedFromWindow()
    }

    // ---- 触摸 ----

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!dialOpen && event.y < height - dp(58f)) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touching = true
                // 手指重新按下就撤销“待收起”，否则轮盘会在你手里突然消失
                removeCallbacks(closeRunnable)
                downX = event.x
                latestX = event.x
                lastX = event.x
                accT = tOf(zoom)
                if (!dialOpen) postDelayed(openRunnable, LONG_PRESS_MS)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                removeCallbacks(closeRunnable)
                latestX = event.x
                if (dialOpen) {
                    // 按每帧手指位移累加，而不是按“离按下点多远”：手指拖到屏幕右边缘也不会卡住，
                    // 略微回摆也不会立刻掉档（超出边界的那段先吃缓冲）。
                    val span = max(width * 0.36f, dp(220f))
                    accT = (accT + (event.x - lastX) / span).coerceIn(-0.35f, 1.35f)
                    lastX = event.x
                    setZoom(zoomAt(accT))
                } else if (abs(event.x - downX) > touchSlop) {
                    removeCallbacks(openRunnable)
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touching = false
                removeCallbacks(openRunnable)
                if (dialOpen) {
                    removeCallbacks(closeRunnable)
                    postDelayed(closeRunnable, AUTO_CLOSE_MS)
                } else {
                    hitStop(event.x, event.y)?.let { picked -> setZoom(picked) }
                }
                return true
            }
        }
        return true
    }

    private fun hitStop(x: Float, y: Float): Float? {
        for ((rect, value) in barHits) {
            if (rect.contains(x, y)) return value
        }
        // 落在两档之间：取最近的一档
        return barHits.minByOrNull { abs(it.first.centerX() - x) }?.second
    }

    private fun setZoom(value: Float) {
        val next = value.coerceIn(minZoom, maxZoom)
        if (abs(next - zoom) < 0.001f) return
        zoom = next
        invalidate()
        onZoomChange?.invoke(zoom)
    }

    // ---- 轮盘开合 ----

    private fun openDial() {
        if (dialOpen) return
        removeCallbacks(closeRunnable)
        dialOpen = true
        // 从当前手指位置起算，长按期间那点漂移不算进拖动
        lastX = latestX
        accT = tOf(zoom)
        animateDial(1f)
    }

    private fun closeDial() {
        if (!dialOpen) return
        if (touching) return
        animateDial(0f)
    }

    private fun animateDial(target: Float) {
        dialAnim?.cancel()
        val from = dialAlpha
        if (abs(from - target) < 0.01f) {
            dialAlpha = target
            if (target == 0f) dialOpen = false
            invalidate()
            return
        }
        dialAnim = ValueAnimator.ofFloat(from, target).apply {
            duration = if (target > from) 160L else 220L
            addUpdateListener {
                dialAlpha = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (target == 0f) {
                        dialOpen = false
                        invalidate()
                    }
                }
            })
            start()
        }
    }

    // ---- 数学 ----

    private fun tOf(value: Float): Float {
        if (maxZoom <= minZoom) return 0f
        val lo = ln(minZoom.toDouble())
        val hi = ln(maxZoom.toDouble())
        return ((ln(value.coerceIn(minZoom, maxZoom).toDouble()) - lo) / (hi - lo)).toFloat().coerceIn(0f, 1f)
    }

    private fun zoomAt(t: Float): Float {
        if (maxZoom <= minZoom) return minZoom
        val lo = ln(minZoom.toDouble())
        val hi = ln(maxZoom.toDouble())
        return exp(lo + t.coerceIn(0f, 1f) * (hi - lo)).toFloat()
    }

    private fun dialRadius(): Float = min(width / 2f * 0.94f, height * 0.9f)

    // ---- 绘制 ----

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return

        if (dialAlpha > 0.01f) {
            canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (dialAlpha * 255).toInt())
            drawDial(canvas)
            canvas.restore()
        }
        if (dialAlpha < 0.45f) drawBar(canvas)
    }

    private fun drawBar(canvas: Canvas) {
        barHits.clear()
        val centerY = height - dp(24f)
        val gap = dp(28f)
        textPaint.textSize = dp(15f)

        val selected = barStops.minByOrNull { abs(ln(it.toDouble()) - ln(zoom.toDouble())) }
            ?: barStops.first()

        val widths = barStops.map { textPaint.measureText(label(it, false)) }
        var total = 0f
        for (w in widths) total += w
        total += gap * (barStops.size - 1)
        var x = (width - total) / 2f

        for ((i, stop) in barStops.withIndex()) {
            val cx = x + widths[i] / 2f
            val on = abs(stop - selected) < 0.01f
            if (on) {
                canvas.drawCircle(cx, centerY, dp(19f), pillPaint)
                textPaint.color = Color.parseColor("#FFB300")
                textPaint.textSize = dp(17f)
            } else {
                textPaint.color = Color.WHITE
                textPaint.textSize = dp(15f)
            }
            canvas.drawText(label(stop, on), cx, centerY + dp(6f), textPaint)
            barHits.add(
                RectF(cx - widths[i] / 2f - gap / 2f, centerY - dp(22f), cx + widths[i] / 2f + gap / 2f, centerY + dp(22f)) to stop
            )
            x += widths[i] + gap
        }
    }

    private fun label(value: Float, selected: Boolean): String {
        val num = when {
            value >= 10f -> value.toInt().toString()
            value == value.toInt().toFloat() -> value.toInt().toString()
            else -> String.format(java.util.Locale.US, "%.1f", value)
        }
        return if (selected) "${num}×" else num
    }

    private fun drawDial(canvas: Canvas) {
        val cx = width / 2f
        val cy = height.toFloat()
        val radius = dialRadius()
        if (radius <= 0f) return

        // 半圆底
        dialPath.reset()
        dialPath.moveTo(cx, cy)
        dialRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        dialPath.arcTo(dialRect, -90f - SPAN, SPAN * 2f, false)
        dialPath.close()
        canvas.drawPath(dialPath, dialBgPaint)

        // 细刻度
        val ticks = 56
        for (i in 0..ticks) {
            val angle = -SPAN + SPAN * 2f * (i.toFloat() / ticks)
            val rad = Math.toRadians(angle.toDouble())
            val sinA = sin(rad).toFloat()
            val cosA = cos(rad).toFloat()
            val inner = radius * 0.88f
            val outer = radius * 0.98f
            canvas.drawLine(cx + sinA * inner, cy - cosA * inner, cx + sinA * outer, cy - cosA * outer, tickPaint)
        }

        // 主刻度数字
        textPaint.textSize = dp(14f)
        for (stop in dialStops) {
            val angle = -SPAN + SPAN * 2f * tOf(stop)
            val rad = Math.toRadians(angle.toDouble())
            val sinA = sin(rad).toFloat()
            val cosA = cos(rad).toFloat()

            canvas.drawLine(
                cx + sinA * radius * 0.82f, cy - cosA * radius * 0.82f,
                cx + sinA * radius * 0.98f, cy - cosA * radius * 0.98f,
                majorPaint
            )
            textPaint.color = Color.WHITE
            canvas.drawText(
                label(stop, false),
                cx + sinA * radius * 0.70f,
                cy - cosA * radius * 0.70f + dp(5f),
                textPaint
            )
        }

        // 指针：橙色一根，位置就是当前倍率
        val angle = -SPAN + SPAN * 2f * tOf(zoom)
        val rad = Math.toRadians(angle.toDouble())
        val sinA = sin(rad).toFloat()
        val cosA = cos(rad).toFloat()
        canvas.drawLine(
            cx + sinA * radius * 0.84f, cy - cosA * radius * 0.84f,
            cx + sinA * radius, cy - cosA * radius,
            pointerPaint
        )
        textPaint.color = Color.parseColor("#FFB300")
        textPaint.textSize = dp(17f)
        canvas.drawText(
            label(zoom, true),
            cx + sinA * radius * 0.58f,
            cy - cosA * radius * 0.58f + dp(6f),
            textPaint
        )
    }
}