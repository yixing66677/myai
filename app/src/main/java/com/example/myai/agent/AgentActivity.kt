package com.example.myai.agent

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.myai.R
import com.example.myai.adb.AdbManager
import com.example.myai.adb.AdbPairingService
import com.example.myai.data.ModelConfig
import com.example.myai.data.Store
import com.example.myai.databinding.ActivityAgentBinding
import com.example.myai.net.ChatApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 自动操作入口界面：选择支持视觉的模型、填写任务目标与步数，
 * 引导开启无障碍/悬浮窗权限，控制 AgentRunner 的开始与停止，并展示运行日志。
 */
class AgentActivity : AppCompatActivity(), AgentRunner.Listener {

    private lateinit var b: ActivityAgentBinding
    private var selected: ModelConfig? = null
    private var agentConnJob: kotlinx.coroutines.Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        b = ActivityAgentBinding.inflate(layoutInflater)
        setContentView(b.root)

        selected = findAgentModel(Store.config.selectedAgentModel) ?: visionModels().firstOrNull()
        renderModel()

        b.tvModel.setOnClickListener { pickModel() }
        b.btnA11y.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .onFailure { Toast.makeText(this, "无法打开无障碍设置", Toast.LENGTH_SHORT).show() }
        }
        b.btnOverlay.setOnClickListener {
            if (Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "已授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            } else {
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                }.onFailure { Toast.makeText(this, "请在列表中找到“我的AI”并允许悬浮窗", Toast.LENGTH_LONG).show() }
            }
        }
        b.btnStart.setOnClickListener { startTask() }
        b.btnStop.setOnClickListener { AgentRunner.stop() }

        // 引擎切换：记住用户选择作为下次默认
        val adbSel = Store.config.agentEngine == "adb"
        b.rgEngine.check(if (adbSel) R.id.rbEngineAdb else R.id.rbEngineA11y)
        b.rgEngine.setOnCheckedChangeListener { _, id ->
            Store.config.agentEngine = if (id == R.id.rbEngineAdb) "adb" else "accessibility"
            Store.saveConfig()
            refreshEngineHint()
        }
        b.btnAdbPairEntry.setOnClickListener {
            AdbPairingService.start(this)
            Toast.makeText(this, "已打开通知栏 ADB 配对面板：填入 无线调试里显示的 IP:配对端口 + 配对码，再点「连接」", Toast.LENGTH_LONG).show()
        }
        refreshEngineHint()

        AgentRunner.setListener(this)
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        refreshAgentConn()
        refreshEngineHint()
    }

    override fun onDestroy() {
        AgentRunner.clearListener(this)
        super.onDestroy()
    }

    @Suppress("MissingSuperCall", "DEPRECATION")
    override fun onBackPressed() {
        if (AgentRunner.state == AgentRunner.State.RUNNING || AgentRunner.state == AgentRunner.State.NEED_MANUAL) {
            AgentRunner.stop()
        }
        finish()
    }

    // ---- 模型选择 ----

    private fun visionModels(): List<ModelConfig> = Store.models.filter { it.supportVision }

    /** 与主界面一致的模型键：显示名称 + ModelId，用于持久化自动操作所选模型。 */
    private fun agentKey(m: ModelConfig?): String = if (m == null) "" else m.displayName + "\n" + m.modelId

    private fun findAgentModel(key: String): ModelConfig? {
        if (key.isEmpty()) return null
        return visionModels().firstOrNull { (it.displayName + "\n" + it.modelId) == key }
    }

    private fun renderModel() {
        b.tvModel.text = selected?.label() ?: "未选择（需支持视觉的模型）"
        refreshAgentConn()
    }

    /** 异步检测当前所选视觉模型的 API 连通性，结果显示在模型行下方。 */
    private fun refreshAgentConn() {
        agentConnJob?.cancel()
        val m = selected
        if (m == null) {
            b.tvAgentConn.text = "视觉模型连接:未选择"
            return
        }
        b.tvAgentConn.text = "正在检测视觉模型连接…"
        agentConnJob = lifecycleScope.launch {
            val reason = withContext(Dispatchers.IO) {
                ChatApi.checkConnection(m.baseUrl, m.apiKey, m.modelId, Store.config.proxy)
            }
            val ok = reason == null
            val sb = android.text.SpannableStringBuilder("视觉模型连接:")
            val start = sb.length
            sb.append(if (ok) "正常" else "失败：$reason")
            sb.setSpan(
                android.text.style.ForegroundColorSpan(
                    getColor(if (ok) com.example.myai.R.color.conn_ok else com.example.myai.R.color.conn_fail)
                ),
                start, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            b.tvAgentConn.text = sb
        }
    }

    private fun pickModel() {
        val list = visionModels()
        if (list.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("没有支持视觉的模型")
                .setMessage("自动操作需要“看屏幕”，请先到「模型与设置」把某个模型勾选“支持视觉”。")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        val names = list.map { it.label() }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择视觉模型")
            .setItems(names) { _, which ->
                selected = list[which]
                Store.config.selectedAgentModel = agentKey(selected)
                Store.saveConfig()
                renderModel()
            }
            .show()
    }

    // ---- 控制 ----

    private fun startTask() {
        val goal = b.etGoal.text.toString().trim()
        if (goal.isEmpty()) {
            Toast.makeText(this, "请填写任务目标", Toast.LENGTH_SHORT).show()
            return
        }
        val model = selected
        if (model == null || !model.supportVision) {
            Toast.makeText(this, "请选择一个支持视觉的模型", Toast.LENGTH_SHORT).show()
            return
        }
        if (model.baseUrl.isBlank() || model.apiKey.isBlank() || model.modelId.isBlank()) {
            Toast.makeText(this, "所选模型的 BaseURL/ApiKey/ModelId 不完整", Toast.LENGTH_LONG).show()
            return
        }
        val svc = AutoAgentService.instance
        val engine = Store.config.agentEngine
        if (engine == "adb") {
            if (!AdbManager.supported) {
                Toast.makeText(this, "本机 Android 低于 11，不支持 ADB 无线调试引擎", Toast.LENGTH_LONG).show()
                return
            }
            if (!AdbManager.isConnected) {
                AlertDialog.Builder(this)
                    .setTitle("ADB 尚未连接")
                    .setMessage("ADB 引擎需先在本机开启「无线调试」并完成配对+连接。点「去配对」打开通知栏面板，填入无线调试页面显示的 IP:端口 与配对码。")
                    .setPositiveButton("去配对") { _, _ ->
                        AdbPairingService.start(this)
                    }
                    .setNegativeButton("改用无障碍") { _, _ ->
                        Store.config.agentEngine = "accessibility"
                        Store.saveConfig()
                        b.rgEngine.check(R.id.rbEngineA11y)
                        refreshEngineHint()
                    }
                    .show()
                return
            }
        } else {
            if (svc == null || !isAccessibilityEnabled()) {
                AlertDialog.Builder(this)
                    .setTitle("尚未开启无障碍")
                    .setMessage("请在无障碍列表中找到「我的AI 自动操作」并开启，然后返回本页面重新开始。也可改用上方 ADB 引擎。")
                    .setPositiveButton("去开启") { _, _ ->
                        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    }
                    .setNegativeButton("取消", null)
                    .show()
                return
            }
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "建议先授予悬浮窗权限，否则运行中无法显示停止按钮", Toast.LENGTH_LONG).show()
        }
        val steps = b.etSteps.text.toString().trim().toIntOrNull()?.coerceIn(1, 100) ?: 20
        b.tvLog.text = ""
        AgentRunner.start(this, svc, model, goal, steps, engine)
        // 关键：把本控制面板切到后台，避免 Agent 第一步就"看到"并误点自己的"停止/无障碍设置"按钮而自杀。
        // 运行状态与停止入口由悬浮窗提供；任务结束后再回到本 App 查看日志。
        moveTaskToBack(true)
    }

    private fun refreshStatus() {
        val on = isAccessibilityEnabled()
        val overlay = Settings.canDrawOverlays(this)
        b.tvStatus.text = "无障碍：${if (on) "已开启" else "未开启"}　悬浮窗：${if (overlay) "已授权" else "未授权"}"
    }

    /** 引擎切换条下方的提示：ADB 选中时显示连接状态并露出「去配对」入口。 */
    private fun refreshEngineHint() {
        val isAdb = Store.config.agentEngine == "adb"
        b.btnAdbPairEntry.visibility = if (isAdb) android.view.View.VISIBLE else android.view.View.GONE
        b.tvEngineHint.text = if (isAdb) {
            if (!AdbManager.supported) "ADB 引擎：本机 Android 低于 11，不支持无线调试"
            else if (AdbManager.isConnected) "ADB 引擎：${AdbManager.statusText()}（截屏/手势走 ADB；中文输入在无障碍服务可用时自动兜底，不可用时仍需切无障碍）"
            else "ADB 引擎：未连接。点右侧「去配对」，在通知栏填入无线调试的 IP:端口 与配对码。"
        } else {
            "无障碍引擎：读取控件树+截屏，可输入中文；ColorOS/MTK 上偶有手势失败，可改用 ADB。"
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = ComponentName(this, AutoAgentService::class.java).flattenToString()
        val enabled = try {
            val list = Settings.Secure.getString(
                contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
            !list.isNullOrEmpty() && list.split(':').any { it.equals(expected, ignoreCase = true) }
        } catch (_: Exception) {
            false
        }
        val master = try {
            Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        } catch (_: Exception) {
            false
        }
        return enabled && master
    }

    // ---- Listener（回到主线程刷新界面）----

    private var reasoningStreaming = false
    private fun now(): String =
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())

    override fun onLog(line: String) {
        runOnUiThread {
            // 若思考流式行尚未收尾，先补一个换行，避免普通日志接在思考行尾部。
            if (reasoningStreaming) { b.tvLog.append("\n"); reasoningStreaming = false }
            b.tvLog.append("[${now()}] $line\n")
            b.svLog.post { b.svLog.fullScroll(android.view.View.FOCUS_DOWN) }
        }
    }

    override fun onReasoningBegin() {
        runOnUiThread { reasoningStreaming = false }
    }

    override fun onReasoningDelta(chunk: String) {
        runOnUiThread {
            if (!reasoningStreaming) {
                b.tvLog.append("[${now()}] 🧠 ")
                reasoningStreaming = true
            }
            b.tvLog.append(chunk)
            b.svLog.post { b.svLog.fullScroll(android.view.View.FOCUS_DOWN) }
        }
    }

    override fun onReasoningEnd() {
        runOnUiThread {
            if (reasoningStreaming) {
                b.tvLog.append("\n")
                reasoningStreaming = false
            }
        }
    }

    override fun onState(state: AgentRunner.State) {
        runOnUiThread {
            val running = state == AgentRunner.State.RUNNING || state == AgentRunner.State.NEED_MANUAL
            b.btnStart.isEnabled = !running
            b.btnStop.isEnabled = running
            when (state) {
                AgentRunner.State.NEED_MANUAL -> b.tvStatus.text = "⏸ 已暂停：请手动完成该界面，处理后用悬浮窗『继续』"
                AgentRunner.State.RUNNING -> b.tvStatus.text = "▶ 自动操作运行中…"
                AgentRunner.State.FINISHED -> { b.tvStatus.text = "✅ 任务完成"; refreshStatus() }
                AgentRunner.State.STOPPED -> { b.tvStatus.text = "⏹ 已停止"; refreshStatus() }
                AgentRunner.State.ERROR -> { b.tvStatus.text = "❌ 出错，详见日志"; refreshStatus() }
                else -> {}
            }
        }
    }

    @Suppress("unused")
    private fun unusedContext(c: Context) = c
}
