package com.example.myai.ui

import android.app.Activity
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.example.myai.R
import com.example.myai.net.McpClient
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * MCP 的 elicitation/create 表单。
 *
 * 服务器在工具执行中途说「我还缺这些信息」，规范要求客户端用自己的界面问用户，再把
 * accept（带数据）/ decline / cancel 回给服务器。这里按 requestedSchema 现场画控件：
 * 枚举画下拉、布尔画开关、整数/小数画数字框，其余按文本处理。
 *
 * 调用方是 MCP 的后台线程，所以用 CountDownLatch 阻塞等用户操作；App 不在前台时直接判拒绝，
 * 不能让一次工具调用在后台无声地卡住五分钟。
 */
object ElicitDialog {

    private const val WAIT_SECONDS = 300L

    fun showAndWait(req: McpClient.ElicitRequest): McpClient.ElicitOutcome {
        val act = Foreground.current ?: return McpClient.ElicitOutcome("decline", null)
        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<McpClient.ElicitOutcome>(1)
        // 先到先得：按钮点了之后再关窗/超时都不会覆盖已有结论
        val settle: (McpClient.ElicitOutcome) -> Unit = { o ->
            if (holder[0] == null) holder[0] = o
            latch.countDown()
        }
        act.runOnUiThread {
            runCatching { build(act, req, settle).show() }
                .onFailure { settle(McpClient.ElicitOutcome("decline", null)) }
        }
        return if (latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
            holder[0] ?: McpClient.ElicitOutcome("cancel", null)
        } else {
            McpClient.ElicitOutcome("cancel", null)
        }
    }

    private class Slot(val field: McpClient.ElicitField, val input: View)

    private fun build(
        act: Activity,
        req: McpClient.ElicitRequest,
        settle: (McpClient.ElicitOutcome) -> Unit
    ): AlertDialog {
        val dp = { v: Int -> (v * act.resources.displayMetrics.density).toInt() }
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }

        root.addView(TextView(act).apply {
            text = req.message
            textSize = 14f
            setTextColor(act.getColor(R.color.text_primary))
        })
        root.addView(TextView(act).apply {
            text = "来自 MCP 服务器：${req.serverName}"
            textSize = 12f
            setPadding(0, dp(6), 0, dp(6))
            setTextColor(act.getColor(R.color.text_hint))
        })

        val slots = ArrayList<Slot>()
        if (req.fields.isEmpty()) {
            root.addView(TextView(act).apply {
                text = "没有需要填写的字段，确认后继续。"
                textSize = 13f
                setTextColor(act.getColor(R.color.text_hint))
            })
        }
        for (f in req.fields) {
            val label = buildString {
                append(f.title)
                if (f.required) append("（必填）")
            }
            root.addView(TextView(act).apply {
                text = label
                textSize = 13f
                setPadding(0, dp(10), 0, dp(2))
                setTextColor(act.getColor(R.color.text_primary))
            })
            if (f.description.isNotBlank()) {
                root.addView(TextView(act).apply {
                    text = f.description
                    textSize = 11f
                    setTextColor(act.getColor(R.color.text_hint))
                })
            }
            val input: View = when {
                f.enumValues.isNotEmpty() -> Spinner(act).apply {
                    adapter = ArrayAdapter(
                        act, android.R.layout.simple_spinner_item, f.enumValues
                    ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
                    val idx = f.enumValues.indexOf(f.default)
                    if (idx > 0) setSelection(idx)
                }
                f.type == "boolean" -> Switch(act).apply {
                    isChecked = f.default.equals("true", ignoreCase = true)
                    // 布尔字段本身就有明确状态，不需要额外标签
                    text = ""
                    setPadding(0, dp(4), 0, dp(4))
                }
                f.type == "integer" -> EditText(act).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
                    hint = "整数"
                    if (f.default.isNotBlank()) setText(f.default)
                }
                f.type == "number" -> EditText(act).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or
                        InputType.TYPE_NUMBER_FLAG_SIGNED
                    hint = "数字"
                    if (f.default.isNotBlank()) setText(f.default)
                }
                else -> EditText(act).apply {
                    inputType = InputType.TYPE_CLASS_TEXT
                    hint = f.description.takeIf { it.isNotBlank() } ?: f.title
                    if (f.default.isNotBlank()) setText(f.default)
                }
            }
            root.addView(input, LinearLayout.LayoutParams(-1, -2))
            slots.add(Slot(f, input))
        }

        val dlg = AlertDialog.Builder(act)
            .setTitle("MCP 需要你确认")
            .setView(androidx.core.widget.NestedScrollView(act).apply { addView(root) })
            .setPositiveButton("提交", null)
            .setNegativeButton("拒绝", null)
            .setNeutralButton("稍后", null)
            .create()

        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val content = JSONObject()
                for (s in slots) {
                    val f = s.field
                    val raw = when (val v = s.input) {
                        is Spinner -> v.selectedItem?.toString().orEmpty()
                        is Switch -> ""
                        is EditText -> v.text.toString().trim()
                        else -> ""
                    }
                    when (f.type) {
                        "boolean" -> content.put(f.name, (s.input as? Switch)?.isChecked == true)
                        "integer" -> {
                            if (raw.isEmpty()) {
                                if (f.required) return@setOnClickListener bad(act, f.title)
                                continue
                            }
                            val n = raw.toIntOrNull()
                                ?: return@setOnClickListener bad(act, "${f.title} 需要填整数")
                            content.put(f.name, n)
                        }
                        "number" -> {
                            if (raw.isEmpty()) {
                                if (f.required) return@setOnClickListener bad(act, f.title)
                                continue
                            }
                            val n = raw.toDoubleOrNull()
                                ?: return@setOnClickListener bad(act, "${f.title} 需要填数字")
                            content.put(f.name, n)
                        }
                        else -> {
                            if (raw.isEmpty()) {
                                if (f.required) return@setOnClickListener bad(act, f.title)
                                continue
                            }
                            content.put(f.name, raw)
                        }
                    }
                }
                settle(McpClient.ElicitOutcome("accept", content))
                dlg.dismiss()
            }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                settle(McpClient.ElicitOutcome("decline", null))
                dlg.dismiss()
            }
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                settle(McpClient.ElicitOutcome("cancel", null))
                dlg.dismiss()
            }
        }
        // 返回键/点外面 = 用户没做选择，按 cancel 回，避免服务器一直等
        dlg.setOnDismissListener { settle(McpClient.ElicitOutcome("cancel", null)) }
        return dlg
    }

    private fun bad(act: Activity, what: String) {
        Toast.makeText(act, "$what 不能留空", Toast.LENGTH_SHORT).show()
    }
}