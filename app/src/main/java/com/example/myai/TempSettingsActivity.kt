package com.example.myai

import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.widget.RadioButton
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.example.myai.data.ModelConfig
import com.example.myai.data.Store
import com.example.myai.databinding.ActivityTempSettingsBinding

/**
 * 临时设置：只改「这一段时间怎么发请求」，不动任何聊天数据，也不动模型配置。
 * 三项都即时生效、即时落盘，回到聊天页立刻按新设置发送。
 */
class TempSettingsActivity : AppCompatActivity() {

    private lateinit var b: ActivityTempSettingsBinding
    private var syncing = false

    /** Pair(下发档位, 界面文字)。"" =不覆盖；"off" = App 内部哨兵，表示强制关思考。 */
    private val efforts = listOf(
        "" to "不改（跟随模型与设置）",
        "off" to "关闭思考",
        "minimal" to "minimal（最省）",
        "low" to "low（少量）",
        "medium" to "medium（中等）",
        "high" to "high（较多）",
        "xhigh" to "xhigh（很多）",
        "max" to "max（拉满）"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Store.init(this)
        com.example.myai.util.ThemeHelper.apply()
        b = ActivityTempSettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        b.toolbar.setNavigationOnClickListener { finish() }

        buildRadios()

        b.swNoHistory.isChecked = Store.config.tempNoHistory
        b.swNoHistory.setOnCheckedChangeListener { _, on ->
            if (syncing) return@setOnCheckedChangeListener
            Store.config.tempNoHistory = on
            Store.saveConfig()
            refreshStatus()
        }

        val saved = Store.config.tempReasoning
        syncing = true
        if (efforts.any { it.first == saved }) {
            b.rgReasoning.check(radioId(efforts.indexOfFirst { it.first == saved }))
            b.etReasonCustom.setText("")
        } else {
            b.etReasonCustom.setText(saved)
            b.rgReasoning.check(radioId(0))
        }
        syncing = false

        b.rgReasoning.setOnCheckedChangeListener { _, checkedId ->
            if (syncing) return@setOnCheckedChangeListener
            // 选了档位就清掉自定义框，免得两处都填着、用户猜不到最终用哪个
            b.etReasonCustom.setText("")
            saveEffort(efforts.getOrNull(checkedId - RADIO_BASE)?.first.orEmpty())
        }
        b.etReasonCustom.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) commitCustom() }
        b.etReasonCustom.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_NEXT) {
                commitCustom(); true
            } else false
        }

        syncing = true
        val savedTemp = Store.config.tempTemperature
        b.etTemp.setText(if (savedTemp >= 0) fmtTemp(savedTemp) else "")
        syncing = false
        b.etTemp.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) commitTemp() }
        b.etTemp.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_NEXT) {
                commitTemp(); true
            } else false
        }
        b.chipTempClear.setOnClickListener { setTempByChip("") }
        b.chipTemp0.setOnClickListener { setTempByChip("0") }
        b.chipTemp03.setOnClickListener { setTempByChip("0.3") }
        b.chipTemp07.setOnClickListener { setTempByChip("0.7") }
        b.chipTemp1.setOnClickListener { setTempByChip("1") }
        b.chipTemp15.setOnClickListener { setTempByChip("1.5") }
        b.chipTemp2.setOnClickListener { setTempByChip("2") }

        b.btnClearTemp.setOnClickListener {
            syncing = true
            Store.config.tempNoHistory = false
            Store.config.tempReasoning = ""
            Store.config.tempTemperature = -1.0
            Store.saveConfig()
            b.swNoHistory.isChecked = false
            b.etReasonCustom.setText("")
            b.rgReasoning.check(radioId(0))
            b.etTemp.setText("")
            syncing = false
            refreshStatus()
        }

        refreshStatus()
    }

    private fun buildRadios() {
        val density = resources.displayMetrics.density
        efforts.forEachIndexed { i, (_, label) ->
            b.rgReasoning.addView(RadioButton(this).apply {
                id = radioId(i)
                text = label
                textSize = 15f
                setTextColor(getColor(R.color.text_primary))
                minHeight = (44 * density).toInt()
            })
        }
    }

    private fun commitCustom() {
        if (syncing) return
        val v = b.etReasonCustom.text?.toString()?.trim().orEmpty()
        if (v.isEmpty()) {
            // 点档位时这里会被清空，若照抄空串就把刚存的档位覆盖掉（退出页面必走 onPause）。
            // 所以空框以「当前选中的档位」为准：手动清空则回到 不改，选档位则保持不变。
            val checked = efforts.getOrNull(b.rgReasoning.checkedRadioButtonId - RADIO_BASE)?.first.orEmpty()
            if (checked == Store.config.tempReasoning) { refreshStatus(); return }
            saveEffort(checked)
            return
        }
        if (v == Store.config.tempReasoning) return
        saveEffort(v)
    }

    /** 直接返回上一页不会触发失焦，退到后台/关闭页面时补一次提交，免得填了数字却没生效。 */
    override fun onPause() {
        super.onPause()
        commitCustom()
        commitTemp()
    }

    private fun setTempByChip(value: String) {
        syncing = true
        b.etTemp.setText(value)
        syncing = false
        saveTemp(value)
    }

    private fun commitTemp() {
        if (syncing) return
        saveTemp(b.etTemp.text?.toString()?.trim().orEmpty())
    }

    private fun saveTemp(raw: String) {
        val parsed = raw.toDoubleOrNull()
        // -1 = 不改（沿用模型配置里的温度）；越界值夹到 0–2，和「模型与设置」保持同一口径
        val stored = if (parsed == null) -1.0 else parsed.coerceIn(0.0, 2.0)
        if (stored == Store.config.tempTemperature && (raw.isEmpty() || raw == fmtTemp(stored))) {
            refreshStatus()
            return
        }
        Store.config.tempTemperature = stored
        Store.saveConfig()
        val shown = if (stored < 0) "" else fmtTemp(stored)
        if (shown != raw) {
            syncing = true
            b.etTemp.setText(shown)
            syncing = false
        }
        refreshStatus()
    }

    /** 0.0 → "0"、0.70 → "0.7"：界面上不出现 0.7000000000000001 这种浮点尾巴。 */
    private fun fmtTemp(d: Double): String =
        if (d == d.toLong().toDouble()) d.toLong().toString() else d.toString()

    private fun saveEffort(value: String) {
        Store.config.tempReasoning = value
        Store.saveConfig()
        refreshStatus()
    }

    /** 当前用的模型1（临时设置作用于对话主链路，档位提示按它给出）。 */
    private fun chatModel(): ModelConfig? {
        val key = Store.config.selectedModel1
        if (key.isEmpty()) return null
        val i = key.indexOf('\n')
        val name = if (i >= 0) key.substring(0, i) else key
        val id = if (i >= 0) key.substring(i + 1) else ""
        return Store.models.firstOrNull { it.displayName == name && it.modelId == id }
    }

    private fun effortLabel(m: ModelConfig?): String = when {
        m == null -> "（尚未选择模型）"
        m.reasoningEffort.isEmpty() -> "未设置（不发思考参数）"
        else -> m.reasoningEffort
    }

    private fun refreshStatus() {
        val m = chatModel()
        val saved = Store.config.tempReasoning
        val savedTemp = Store.config.tempTemperature
        b.tvModelDefault.text = if (m == null) "模型与设置：还没选择模型1"
            else "模型与设置里「${m.displayName.ifBlank { m.modelId }}」当前是 ${effortLabel(m)}"
        b.tvModelTemp.text = if (m == null) "模型与设置：还没选择模型1"
            else "模型与设置里「${m.displayName.ifBlank { m.modelId }}」当前是 ${fmtTemp(m.temperature)}"
        b.tvTempStatus.text = buildString {
            append(if (Store.config.tempNoHistory) "现在：每次只发这一句，不带之前的聊天内容\n"
            else "现在：照常带上之前的聊天内容\n")
            append(when {
                saved.isEmpty() -> "思考强度：跟随模型设置（${effortLabel(m)}）\n"
                saved == "off" -> "思考强度：强制关闭思考\n"
                else -> "思考强度：强制使用「$saved」\n"
            })
            append(if (savedTemp < 0) "温度：跟随模型设置（${if (m == null) "0.7" else fmtTemp(m.temperature)}）"
            else "温度：强制使用 ${fmtTemp(savedTemp)}")
        }
    }

    private companion object {
        const val RADIO_BASE = 2000
        fun radioId(index: Int) = RADIO_BASE + index
    }
}
