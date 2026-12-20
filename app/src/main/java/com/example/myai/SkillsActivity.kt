package com.example.myai

import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.example.myai.adb.AdbManager
import com.example.myai.adb.AdbPairingService
import com.example.myai.data.Store
import com.example.myai.databinding.ActivitySkillsBinding
import com.example.myai.net.Skills

/**
 * 技能管理界面：每个技能一行（名称 + 启用开关）。长按有参数的技能弹出编辑对话框设置参数；
 * 无参数技能长按给出说明。参数写回 [Store.config]，由 [Skills]/ChatApi 在调用时读取。
 */
class SkillsActivity : AppCompatActivity() {

    private lateinit var b: ActivitySkillsBinding
    private val subViews = HashMap<String, TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        b = ActivitySkillsBinding.inflate(layoutInflater)
        setContentView(b.root)
        Store.init(this)
        ViewCompat.setOnApplyWindowInsetsListener(b.skillsRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, 0)
            b.llSkills.updatePadding(bottom = bars.bottom + dp(24))
            insets
        }
        b.toolbar.setNavigationOnClickListener { finish() }

        Skills.all.forEach { addRow(it) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun addRow(skill: Skills.Skill) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(0, dp(6), 0, dp(6))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this).apply {
            text = skill.label
            textSize = 16f
            setTextColor(ContextCompat.getColor(this@SkillsActivity, R.color.text_primary))
        })
        val sub = TextView(this).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@SkillsActivity, R.color.text_secondary))
            text = summaryFor(skill.name)
        }
        col.addView(sub)
        subViews[skill.name] = sub

        val sw = SwitchCompat(this).apply {
            isChecked = Skills.isEnabled(skill.name)
            setOnCheckedChangeListener { _, checked ->
                Skills.setEnabled(skill.name, checked)
                Store.saveConfig()
            }
        }
        row.addView(col)
        row.addView(sw)
        row.setOnLongClickListener { openEdit(skill.name); true }
        b.llSkills.addView(row)
    }

    /** 行下方摘要：当前参数一览；无参数技能给出提示。 */
    private fun summaryFor(name: String): String = when (name) {
        "generate_image" -> "模型：" + mediaModelLabel(Store.config.imageModelKey)
        "generate_video" -> "模型：" + mediaModelLabel(Store.config.videoModelKey)
        "browser" -> "默认引擎：" + arrayOf("必应", "百度", "搜狗")[Store.config.browserEngine.coerceIn(0, 2)]
        "subagent" -> "深度 ${Store.config.subagentMaxDepth} · 并发 ${Store.config.subagentConcurrency} · 任务≤${Store.config.subagentMaxTasks} · " +
            (if (Store.config.subagentAllowModelChoice) "可指定模型" else "沿用主模型")
        "adb" -> if (AdbManager.isConnected) AdbManager.statusText() else "未连接 · 长按去配对"
        "image_scramble" -> "分块 1×1 ~ 64×64 任意格数 · 结果存私有目录"
        "ask_user" -> "单选 / 多选 / 自定义回答 · 超时 ${Store.config.askUserTimeoutSec} 秒"
        "calculator" -> "无参数"
        "open_app" -> "无参数"
        else -> ""
    }

    private fun refresh(name: String) { subViews[name]?.text = summaryFor(name) }

    private fun mediaModelLabel(key: String): String =
        if (key.isEmpty()) "自动（按能力挑）" else key.substringBefore("\n").ifBlank { "自动" }

    private fun openEdit(name: String) {
        when (name) {
            "generate_image" -> pickMediaModel(name, "选择生成图片所用模型", Store.config.imageModelKey) { Store.config.imageModelKey = it }
            "generate_video" -> pickMediaModel(name, "选择生成视频所用模型", Store.config.videoModelKey) { Store.config.videoModelKey = it }
            "browser" -> pickBrowserEngine()
            "subagent" -> editSubagent()
            "adb" -> editAdb()
            "ask_user" -> editAskUser()
            "image_scramble" -> androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("图片混淆还原")
                .setMessage(
                    "用法：把图片和一句话一起发给我，例如「用 8×8 切割这张图，保留边缘，种子 666」「用同样的 8×8、种子 666、保留边缘还原这张图」。\n\n" +
                        "· 分块：1×1、5×5、8×8，也可以说 2、3、4、6、10、16 等任意 1~64 的格数，只要切割和还原时一致就行。\n" +
                        "· 种子：不给的话会自动生成一个，并在结果里告诉你。\n" +
                        "· 边缘：默认「保留边缘」，输出尺寸和原图一模一样，边缘不满一格也参与打乱，代价是还原后可能冒出少量透明小点；" +
                        "想逐像素完全还原就说「去掉边缘/裁边」，这时右侧、底部不凑整的部分会被切掉，各最多少 block-1 像素（8×8 少 7、16×16 少 15、32×32 少 31）。\n\n" +
                        "还原必须用和切割时完全相同的格数、种子和边缘模式，差一项就只能得到乱码。\n\n" +
                        "打乱结果固定保存为 PNG。别转成 JPG、也别经微信/QQ 二次压缩后再拿来还原，那样会有噪点甚至还原不出来。"
                )
                .setPositiveButton("知道了", null).show()
            else -> androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("无可设置参数")
                .setMessage("该技能仅可启用/禁用，没有额外参数。")
                .setPositiveButton("知道了", null).show()
        }
    }

    private fun pickMediaModel(skillName: String, title: String, current: String, save: (String) -> Unit) {
        val capable = Store.models.filter {
            when (skillName) {
                "generate_image" -> it.imageOutput || it.imageToImage
                else -> it.videoOutput || it.imageToVideo
            }
        }
        val labels = ArrayList<String>(); labels.add("自动（按能力挑）")
        val keys = ArrayList<String>(); keys.add("")
        capable.forEach { labels.add(it.label()); keys.add(it.displayName + "\n" + it.modelId) }
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle(title)
            .setItems(labels.toTypedArray()) { _, which ->
                save(keys[which]); Store.saveConfig(); refresh(skillName)
            }.show()
    }

    private fun pickBrowserEngine() {
        val labels = arrayOf("必应", "百度", "搜狗")
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("默认搜索引擎")
            .setItems(labels) { _, which ->
                Store.config.browserEngine = which; Store.saveConfig(); refresh("browser")
            }.show()
    }

    private fun editSubagent() {
        val pad = dp(20)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, 0)
        }
        val cfg = Store.config
        // 递归深度
        form.addView(label("最大递归深度（1=子助手不再派子助手）"))
        val depthValues = intArrayOf(1, 2, 3)
        val depthSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@SkillsActivity, android.R.layout.simple_spinner_dropdown_item,
                arrayOf("1 层", "2 层", "3 层"))
            setSelection((cfg.subagentMaxDepth - 1).coerceIn(0, 2))
        }
        form.addView(depthSpinner)
        // 同时运行上限
        form.addView(label("同时运行上限（1=顺序执行）"))
        val etConcurrency = editText(cfg.subagentConcurrency.toString(), number = true)
        form.addView(etConcurrency)
        // 子任务数上限
        form.addView(label("单次子任务数上限"))
        val etTasks = editText(cfg.subagentMaxTasks.toString(), number = true)
        form.addView(etTasks)
        // 允许选模型
        val swModel = SwitchCompat(this).apply {
            text = "允许 AI 给子代理选模型"; isChecked = cfg.subagentAllowModelChoice
        }
        form.addView(swModel)

        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("子助手参数")
            .setView(form)
            .setPositiveButton("保存") { _, _ ->
                cfg.subagentMaxDepth = depthValues[depthSpinner.selectedItemPosition].coerceIn(1, 3)
                cfg.subagentConcurrency = etConcurrency.text.toString().trim().toIntOrNull()?.coerceIn(1, 8) ?: 1
                cfg.subagentMaxTasks = etTasks.text.toString().trim().toIntOrNull()?.coerceIn(1, 16) ?: 6
                cfg.subagentAllowModelChoice = swModel.isChecked
                Store.saveConfig(); refresh("subagent")
            }
            .setNegativeButton("取消", null).show()
    }

    private fun editAdb() {
        val msg = AdbManager.statusText() +
            "\n\n连接并开启本技能后，模型可通过 adb_shell 在本机执行一条 shell 命令：普通文件查看/复制（ls、pwd、cat、cp）、系统状态查询（getprop、dumpsys、pm list、settings get）、截屏/手势/启动应用（screencap、input tap/swipe、am start）。\n" +
            "rm/rmdir、重启/关机、settings put/delete、pm uninstall/disable/clear/revoke、am force-stop/kill、mount/remount、setprop、content delete、dd、format、chmod/chown/chgrp 等破坏性命令会被拦截。中文输入在无障碍服务可用时自动兜底；配对/连接在通知栏面板完成。"
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("ADB命令")
            .setMessage(msg)
            .setPositiveButton("去配对") { _, _ ->
                AdbPairingService.start(this)
            }
            .setNeutralButton("无线调试设置") { _, _ ->
                runCatching {
                    startActivity(android.content.Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS")
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure {
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            .setNegativeButton("关闭", null).show()
    }

    private fun editAskUser() {
        val labels = arrayOf(
            "0 秒（不超时，一直等）",
            "60 秒（快，可能来不及看）",
            "120 秒（默认）",
            "180 秒",
            "300 秒（慢慢想）"
        )
        val values = intArrayOf(0, 60, 120, 180, 300)
        val pad = dp(20)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
        }
        val note = TextView(this).apply {
            text = "模型在需要拍板、缺关键信息或要做不可逆操作前弹选择卡片，支持单选、多选和自己填写；跳过或超时后按当前已选内容和默认继续。"
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@SkillsActivity, R.color.text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        form.addView(note)
        form.addView(label("等待时长（0 = 不超时、一直等；否则超时后按已选内容继续）"))
        val current = Store.config.askUserTimeoutSec
        val currentIndex = values.indexOf(current).let { if (it < 0) 2 else it }
        val timeoutSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@SkillsActivity, android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(currentIndex)
        }
        form.addView(timeoutSpinner)

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("询问用户（选项卡）")
            .setView(form)
            .setPositiveButton("保存") { _, _ ->
                Store.config.askUserTimeoutSec =
                    values.getOrElse(timeoutSpinner.selectedItemPosition) { 120 }.coerceIn(0, 600)
                Store.saveConfig()
                refresh("ask_user")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(ContextCompat.getColor(this@SkillsActivity, R.color.text_secondary))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
    }

    private fun editText(value: String, number: Boolean) = android.widget.EditText(this).apply {
        setText(value)
        if (number) inputType = android.text.InputType.TYPE_CLASS_NUMBER
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }
}
