package com.example.myai.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.example.myai.R
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * 模型主动问用户时，贴在输入框上方的内嵌卡片（不是独立弹窗）。
 *
 * 设计上和 [ElicitDialog] 不一样：弹窗会盖住聊天记录，用户想翻前面的上下文来回答就被挡住了。
 * 这里卡片嵌在主界面输入栏上方，高度封顶在小半个屏幕以内，聊天列表照常能上下滑；
 * 工具执行线程用 CountDownLatch 阻塞等待，用户选完把答案当工具结果回给模型，气泡不断。
 *
 * 选项一行一条、不换行：标签太长用省略号收起来，点这一行在旁边弹个小气泡看完整内容；
 * 多题时一页一题，左右滑动或点 < > 切换；超时按"已选 + 默认"自动提交。
 */
object AskUserPanel {

    data class Option(val label: String, val description: String)

    data class Question(
        val id: String,
        val title: String,
        val detail: String,
        val multi: Boolean,
        val allowCustom: Boolean,
        val required: Boolean,
        val options: List<Option>
    )

    data class Answer(
        val id: String,
        val title: String,
        val selected: List<String>,
        val custom: String
    )

    /** status: answered / skipped / timeout / no_ui / busy / bad_request */
    data class Outcome(val status: String, val answers: List<Answer>, val timedOut: Boolean)

    /** 同一时刻只允许一张提问卡片，避免并发弹好几个。 */
    private val busy = AtomicBoolean(false)

    /** 选项的显示内容：标签 + 说明，点行时一起塞进气泡。 */
    private class OptUi(val label: String, val desc: String)

    private class Page(
        val q: Question,
        val view: View,
        val controls: List<CompoundButton>,
        val custom: EditText?
    )

    /** 高度封顶的滚动框：内容比上限矮就 wrap，超过就自己滚，不会把主界面顶走。 */
    private class MaxHeightScrollView(ctx: Context, var maxHeight: Int) : ScrollView(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST))
        }
    }

    fun showAndWait(questions: List<Question>, timeoutSec: Int): Outcome {
        if (questions.isEmpty()) return Outcome("bad_request", emptyList(), false)
        val act = Foreground.current ?: return Outcome("no_ui", emptyList(), false)
        if (act.isFinishing || act.isDestroyed) return Outcome("no_ui", emptyList(), false)
        if (!busy.compareAndSet(false, true)) return Outcome("busy", emptyList(), false)
        try {
            val latch = CountDownLatch(1)
            val holder = arrayOfNulls<Outcome>(1)
            val settle: (Outcome) -> Unit = { o ->
                synchronized(holder) { if (holder[0] == null) holder[0] = o }
                latch.countDown()
            }
            act.runOnUiThread {
                runCatching { attach(act, questions, timeoutSec, settle) }
                    .onFailure { settle(Outcome("bad_request", emptyList(), false)) }
            }
            // timeoutSec <= 0 表示不超时：一直等到用户操作；否则比卡片自己的超时多等一点
            if (timeoutSec <= 0) {
                latch.await()
            } else {
                latch.await((timeoutSec + 20).toLong(), TimeUnit.SECONDS)
            }
            return synchronized(holder) { holder[0] } ?: Outcome("timeout", emptyList(), true)
        } catch (e: Exception) {
            return Outcome("bad_request", emptyList(), false)
        } finally {
            busy.set(false)
        }
    }

    private fun attach(
        act: Activity,
        questions: List<Question>,
        timeoutSec: Int,
        settle: (Outcome) -> Unit
    ) {
        val slot = act.findViewById<FrameLayout>(R.id.askUserSlot) ?: return settle(Outcome("no_ui", emptyList(), false))
        val dp = { v: Int -> (v * act.resources.displayMetrics.density).toInt() }
        val primary = act.getColor(R.color.text_primary)
        val hint = act.getColor(R.color.text_hint)
        val surface = act.getColor(R.color.surface)

        val pages = ArrayList<Page>()
        for (q in questions) pages.add(buildPage(act, q, dp, primary, hint, ::showBubbleSafe))

        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surface)
            elevation = dp(8).toFloat()
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }

        // 标题行：左侧标题，右侧关闭（等同跳过）
        val header = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(act).apply {
            text = if (questions.size > 1) "模型想确认一下（${questions.size} 题）" else "模型想确认一下"
            textSize = 14f
            setTextColor(primary)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val close = TextView(act).apply {
            text = "✕"
            textSize = 17f
            setTextColor(hint)
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(4), 0)
            contentDescription = "跳过提问"
        }
        header.addView(title)
        header.addView(close)
        root.addView(header)

        val countdown = TextView(act).apply {
            textSize = 11f
            setTextColor(hint)
            setPadding(0, dp(2), 0, 0)
        }
        root.addView(countdown)

        // 题目 + 选项 + 自定义回答，放在封顶高度的滚动框里；翻页和按钮始终在外面
        val inner = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val container = FrameLayout(act).apply { setPadding(0, dp(2), 0, 0) }
        pages.forEach { p ->
            p.view.visibility = View.GONE
            container.addView(p.view, FrameLayout.LayoutParams(-1, -2))
        }
        inner.addView(container, LinearLayout.LayoutParams(-1, -2))

        val scroll = MaxHeightScrollView(act, dp(160)).apply { addView(inner, LinearLayout.LayoutParams(-1, -2)) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, -2))

        // 底行：左边翻页，右边跳过 / 提交回答，一行放下省高度
        val bottom = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        val pager = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val prev = TextView(act).apply {
            text = "‹"
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(primary)
            setPadding(dp(12), 0, dp(12), 0)
        }
        val pageLabel = TextView(act).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(hint)
            setPadding(dp(6), 0, dp(6), 0)
        }
        val next = TextView(act).apply {
            text = "›"
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(primary)
            setPadding(dp(12), 0, dp(12), 0)
        }
        pager.addView(prev)
        pager.addView(pageLabel)
        pager.addView(next)
        if (questions.size <= 1) pager.visibility = View.GONE
        bottom.addView(pager)

        val skipBtn = Button(act).apply {
            text = "跳过"
            textSize = 13f
            setTextColor(hint)
            setBackgroundColor(0)
            setPadding(dp(10), 0, dp(10), 0)
            elevation = 0f
        }
        val submitBtn = Button(act).apply {
            text = "提交回答"
            textSize = 13f
            setTextColor(act.getColor(R.color.primary))
            setBackgroundColor(0)
            setPadding(dp(10), 0, dp(10), 0)
            elevation = 0f
        }
        bottom.addView(skipBtn)
        bottom.addView(submitBtn)
        root.addView(bottom)

        // 整张卡片总高不超过屏幕 1/3：先量出标题、倒计时、底行这些固定部分占多高，
        // 题目/选项区只能用剩下的额度，超出就在卡片内部上下滚。
        val screenH = act.resources.displayMetrics.heightPixels
        val widthMs = View.MeasureSpec.makeMeasureSpec(act.resources.displayMetrics.widthPixels, View.MeasureSpec.AT_MOST)
        val unspecMs = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        header.measure(widthMs, unspecMs)
        countdown.measure(widthMs, unspecMs)
        bottom.measure(widthMs, unspecMs)
        val chromeH = header.measuredHeight + countdown.measuredHeight + bottom.measuredHeight + dp(12)
        scroll.maxHeight = (screenH / 3 - chromeH).coerceAtLeast(dp(120))

        var index = 0
        var forward = true
        var detached = false

        fun collect(p: Page): Answer {
            val sel = ArrayList<String>()
            p.controls.forEach { c ->
                if (c.isChecked) (c.tag as? OptUi)?.let { sel.add(it.label) }
            }
            val custom = p.custom?.text?.toString()?.trim().orEmpty()
            return Answer(p.q.id, p.q.title, sel, custom)
        }

        fun cleanup() {
            if (detached) return
            detached = true
            dismissBubble()
            slot.removeAllViews()
            slot.visibility = View.GONE
            // 提问期间锁掉主输入框，免得一边等答案一边又发出新消息
            act.findViewById<View>(R.id.inputBar)?.apply {
                isEnabled = true
                alpha = 1f
            }
        }

        fun finish(o: Outcome) {
            settle(o)
            act.runOnUiThread { cleanup() }
        }

        fun submit(timedOut: Boolean) {
            val answers = pages.map { collect(it) }
            finish(Outcome(if (timedOut) "timeout" else "answered", answers, timedOut))
        }

        fun render(animate: Boolean) {
            pages.forEachIndexed { i, p -> p.view.visibility = if (i == index) View.VISIBLE else View.GONE }
            if (questions.size > 1) {
                pageLabel.text = "${index + 1} / ${questions.size}"
                prev.alpha = if (index == 0) 0.3f else 1f
                next.alpha = if (index == questions.size - 1) 0.3f else 1f
            } else {
                pageLabel.text = ""
            }
            if (animate) {
                val v = pages[index].view
                v.translationX = (if (forward) 1 else -1) * dp(56).toFloat()
                v.alpha = 0f
                v.animate().translationX(0f).alpha(1f).setDuration(170).start()
            }
        }

        fun go(delta: Int) {
            val target = index + delta
            if (target !in pages.indices) return
            forward = delta > 0
            index = target
            render(true)
        }

        // 左右滑动切题：直接看按下/抬起的位移，不依赖 GestureDetector 的签名（不同 API 版本 nullability 不一致）
        var downX = 0f
        var downY = 0f
        container.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                }
                MotionEvent.ACTION_UP -> {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (abs(dx) > dp(56) && abs(dx) > abs(dy) * 1.4f) go(if (dx < 0) 1 else -1)
                }
            }
            false
        }

        prev.setOnClickListener { go(-1) }
        next.setOnClickListener { go(1) }
        close.setOnClickListener { finish(Outcome("skipped", emptyList(), false)) }
        skipBtn.setOnClickListener { finish(Outcome("skipped", emptyList(), false)) }

        submitBtn.setOnClickListener {
            // 必填题没答：跳到那一题，别直接拦死
            val missing = pages.indexOfFirst { p ->
                p.q.required && collect(p).let { it.selected.isEmpty() && it.custom.isBlank() }
            }
            if (missing >= 0) {
                forward = missing > index
                index = missing
                render(true)
                Toast.makeText(act, "第 ${missing + 1} 题是必答题，选一个或自己填", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            submit(false)
        }

        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        if (timeoutSec <= 0) {
            // 0 = 不超时：不倒计时，一直等到用户提交或跳过
            countdown.text = "不超时，选完再提交"
        } else {
            // 倒计时：每半秒刷新，到 0 就按"已选 + 默认"提交，别把对话一直吊着
            val deadline = System.currentTimeMillis() + timeoutSec * 1000L
            val tick = object : Runnable {
                override fun run() {
                    if (detached) return
                    val left = ((deadline - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                    countdown.text = when {
                        left > 0 -> "还剩 $left 秒，超时自动按当前选择继续"
                        else -> "已超时，按当前选择继续"
                    }
                    if (left <= 0) {
                        submit(true)
                        return
                    }
                    handler.postDelayed(this, 500L)
                }
            }
            handler.post(tick)
        }

        // 挂上界面并锁住主输入框
        slot.removeAllViews()
        slot.addView(root, FrameLayout.LayoutParams(-1, -2))
        slot.visibility = View.VISIBLE
        act.findViewById<View>(R.id.inputBar)?.apply {
            isEnabled = false
            alpha = 0.45f
        }
        render(false)
    }

    // 选项气泡：点行弹出，显示被省略掉的完整标签和说明；再点别处或下一行自动收
    private var bubble: PopupWindow? = null

    private fun dismissBubble() {
        runCatching { bubble?.dismiss() }
        bubble = null
    }

    private fun showBubbleSafe(act: Activity, anchor: View, opt: OptUi) {
        dismissBubble()
        val dp = { v: Int -> (v * act.resources.displayMetrics.density).toInt() }
        val hint = act.getColor(R.color.text_hint)
        val label = opt.label
        val desc = opt.desc
        if (label.isBlank() && desc.isBlank()) return

        val tv = TextView(act).apply {
            text = buildString {
                if (label.isNotBlank()) append(label)
                if (desc.isNotBlank()) {
                    if (isNotEmpty()) append("\n")
                    append(desc)
                }
            }
            textSize = 13f
            setTextColor(act.getColor(R.color.text_primary))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxWidth = dp(260)
        }
        val bg = GradientDrawable().apply {
            setColor(act.getColor(R.color.surface))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), hint)
        }
        tv.background = bg
        val pw = PopupWindow(tv, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            isFocusable = false
            isOutsideTouchable = true
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            elevation = dp(8).toFloat()
        }
        bubble = pw
        pw.setOnDismissListener { bubble = null }
        pw.showAsDropDown(anchor, dp(-8), dp(8))
    }

    private fun buildPage(
        act: Activity,
        q: Question,
        dp: (Int) -> Int,
        primary: Int,
        hint: Int,
        onRowTap: (Activity, View, OptUi) -> Unit
    ): Page {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        box.addView(TextView(act).apply {
            text = q.title
            textSize = 14f
            setTextColor(primary)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(1), 0, dp(1))
        })
        if (q.detail.isNotBlank()) {
            box.addView(TextView(act).apply {
                text = q.detail
                textSize = 11f
                setTextColor(hint)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, 0, 0, dp(2))
            })
        }

        val controls = ArrayList<CompoundButton>()

        if (q.options.isNotEmpty()) {
            q.options.forEach { o ->
                val opt = OptUi(o.label, o.description)
                val control: CompoundButton = if (q.multi) CheckBox(act) else RadioButton(act)
                control.text = ""
                control.tag = opt
                // 控件自己不响应点击：选中/取消统一交给整行处理，避免单选按钮内部状态和代码打架
                control.isClickable = false
                control.setFocusable(false)
                control.minimumHeight = dp(28)
                control.minimumWidth = dp(28)
                control.setMinHeight(dp(28))
                control.setMinWidth(dp(28))
                control.setPadding(0, 0, 0, 0)
                control.layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                val labelTv = TextView(act).apply {
                    text = o.label
                    textSize = 14f
                    setTextColor(primary)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    setPadding(dp(6), 0, 0, 0)
                }
                val row = LinearLayout(act).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(36)
                    setPadding(dp(1), 0, dp(1), 0)
                    isClickable = true
                    // 点行选中/取消；长按该行弹出完整内容气泡
                    setOnClickListener {
                        if (q.multi) {
                            control.isChecked = !control.isChecked
                        } else {
                            val was = control.isChecked
                            controls.forEach { it.isChecked = false }
                            control.isChecked = !was
                        }
                    }
                    setOnLongClickListener {
                        onRowTap(act, this, opt)
                        true
                    }
                }
                row.addView(control)
                row.addView(labelTv)
                box.addView(row, LinearLayout.LayoutParams(-1, -2))
                controls.add(control)
            }
        }

        val custom: EditText? = if (q.allowCustom || q.options.isEmpty()) {
            val row = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(3), 0, 0)
            }
            row.addView(TextView(act).apply {
                text = if (q.options.isEmpty()) "你的回答" else "其他"
                textSize = 12f
                setTextColor(hint)
                setPadding(0, 0, dp(8), 0)
            })
            val et = EditText(act).apply {
                setHint(if (q.options.isEmpty()) "在这里填写" else "不在上面选项里的答案")
                textSize = 14f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 1
                maxLines = 2
                setTextColor(primary)
                setHintTextColor(hint)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            row.addView(et)
            box.addView(row, LinearLayout.LayoutParams(-1, -2))
            et
        } else null

        return Page(q, box, controls, custom)
    }
}
