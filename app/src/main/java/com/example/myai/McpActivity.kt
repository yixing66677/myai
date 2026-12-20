package com.example.myai

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.example.myai.data.McpServer
import com.example.myai.data.Store
import com.example.myai.databinding.ActivityMcpBinding
import com.example.myai.net.McpClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * MCP 服务器管理页。
 * - 点某行：测试连接 → 展示协议版本、能力、工具清单（可勾选启用哪些工具）
 * - 长按某行：编辑 / 测试连接 / 查看工具 / 复制地址 / 删除
 * - 底部：添加 / 导入（兼容常见 mcpServers JSON）/ 导出（复制到剪贴板）/ 全部测试
 */
class McpActivity : AppCompatActivity() {

    private lateinit var b: ActivityMcpBinding

    /** serverId -> 最近一次连接状态文案 */
    private val status = HashMap<String, String>()
    /** serverId -> 最近一次拉到的工具，避免重复请求 */
    private val toolsCache = HashMap<String, List<McpClient.ToolDef>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        b = ActivityMcpBinding.inflate(layoutInflater)
        setContentView(b.root)
        Store.init(this)
        ViewCompat.setOnApplyWindowInsetsListener(b.mcpRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        b.toolbar.setNavigationOnClickListener { finish() }
        b.btnAddMcp.setOnClickListener { showEditor(null) }
        b.btnImportMcp.setOnClickListener { showImport() }
        b.btnExportMcp.setOnClickListener { exportAll() }
        b.btnTestAllMcp.setOnClickListener { testAll() }
        render()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---------------- 列表 ----------------

    private fun render() {
        b.llMcp.removeAllViews()
        Store.mcpServers.forEach { server -> b.llMcp.addView(rowFor(server)) }
        if (Store.mcpServers.isEmpty()) b.llMcp.addView(TextView(this).apply {
            text = "还没有 MCP 服务器，点下方「添加」，或粘贴一段 mcpServers JSON 用「导入」。"
            textSize = 14f
            setTextColor(ContextCompat.getColor(this@McpActivity, R.color.text_secondary))
            setPadding(0, dp(16), 0, dp(16))
        })
    }

    private fun rowFor(server: McpServer) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(64)
        setPadding(0, dp(8), 0, dp(8))
        val col = LinearLayout(this@McpActivity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this@McpActivity).apply {
            text = server.displayName()
            textSize = 16f
            setTextColor(ContextCompat.getColor(this@McpActivity, R.color.text_primary))
        })
        col.addView(TextView(this@McpActivity).apply {
            text = server.url
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setTextColor(ContextCompat.getColor(this@McpActivity, R.color.text_secondary))
        })
        val st = status[server.id]
        col.addView(TextView(this@McpActivity).apply {
            text = st ?: if (server.enabled) "未测试，点这一行测试连接" else "已停用"
            textSize = 12f
            setTextColor(
                when {
                    st == null || st == "已停用" -> ContextCompat.getColor(this@McpActivity, R.color.text_secondary)
                    st.startsWith("连接失败") || st.startsWith("失败") -> 0xFFE5484D.toInt()
                    st == "连接中…" -> ContextCompat.getColor(this@McpActivity, R.color.text_secondary)
                    else -> 0xFF2FA36B.toInt()
                }
            )
            setPadding(0, dp(2), 0, 0)
        })
        addView(col)
        addView(SwitchCompat(this@McpActivity).apply {
            isChecked = server.enabled
            setOnCheckedChangeListener { _, checked ->
                server.enabled = checked
                Store.saveMcpServers()
                if (checked) McpClient.invalidate(server.id) else McpClient.close(server)
                if (checked) status.remove(server.id) else status[server.id] = "已停用"
                render()
            }
        })
        setOnClickListener { testOne(server) { r -> showTestResult(server, r) } }
        setOnLongClickListener { showMenu(server); true }
    }

    // ---------------- 连接测试 ----------------

    private fun testOne(server: McpServer, then: ((McpClient.TestResult) -> Unit)? = null) {
        status[server.id] = "连接中…"
        render()
        Thread {
            val r = McpClient.testConnection(server)
            runOnUiThread {
                status[server.id] = if (r.ok) {
                    "已连接 · ${r.tools.size} 个工具 · 协议 ${r.protocolVersion}"
                } else {
                    "连接失败：" + (r.message ?: "未知错误")
                }
                if (r.ok) toolsCache[server.id] = r.tools
                render()
                then?.invoke(r)
            }
        }.start()
    }

    private fun testAll() {
        val list = Store.mcpServers.toList()
        if (list.isEmpty()) { toast("还没有服务器"); return }
        Thread {
            for (s in list) {
                runOnUiThread { status[s.id] = "连接中…"; render() }
                val r = McpClient.testConnection(s)
                runOnUiThread {
                    status[s.id] = if (r.ok) "已连接 · ${r.tools.size} 个工具 · 协议 ${r.protocolVersion}"
                    else "连接失败：" + (r.message ?: "未知错误")
                    if (r.ok) toolsCache[s.id] = r.tools
                    render()
                }
            }
            runOnUiThread { toast("全部测试完成") }
        }.start()
    }

    private fun showTestResult(server: McpServer, r: McpClient.TestResult) {
        val sb = StringBuilder()
        if (r.ok) {
            sb.append("服务器：").append(r.serverName.ifBlank { "未声明" })
            if (r.serverVersion.isNotBlank()) sb.append("（").append(r.serverVersion).append("）")
            sb.append("\n协议版本：").append(r.protocolVersion)
            sb.append("\n能力：").append(if (r.capabilities.isEmpty()) "未声明" else r.capabilities.joinToString("、"))
            sb.append("\n耗时：").append(r.elapsedMs).append(" ms")
            sb.append("\n工具 ").append(r.tools.size).append(" 个：")
            if (r.instructions.isNotBlank()) {
                sb.append("\n\n服务器说明：").append(r.instructions.take(300))
            }
        } else {
            sb.append("连接失败：").append(r.message)
            sb.append("\n\n耗时：").append(r.elapsedMs).append(" ms")
            sb.append("\n\n常见原因：地址不是 Streamable HTTP 端点（有些服务要给 /mcp 后缀）、需要 API Key 放在请求头、服务器只支持 SSE 老协议、或手机网络访问不了该域名。")
        }
        AlertDialog.Builder(this)
            .setTitle(if (r.ok) "${server.displayName()} 连接正常" else "${server.displayName()} 连接失败")
            .setMessage(sb.toString())
            .setPositiveButton("关闭", null)
            .apply {
                if (r.ok) setNeutralButton("选择工具") { _, _ -> showToolsDialog(server, r.tools) }
            }
            .show()
    }

    /** 勾选要启用的工具，没勾的写进 disabledTools，之后不再下发给模型。 */
    private fun showToolsDialog(server: McpServer, tools: List<McpClient.ToolDef>) {
        if (tools.isEmpty()) { toast("这个服务器没有工具"); return }
        val disabled = server.disabledSet().toMutableSet()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val pairs = ArrayList<Pair<CheckBox, String>>()
        tools.forEach { t ->
            val cb = CheckBox(this).apply {
                isChecked = t.name !in disabled
                textSize = 13f
                text = t.name + if (t.description.isNotBlank()) "\n" + t.description.replace(Regex("\\s+"), " ").take(70) else ""
            }
            box.addView(cb)
            pairs.add(cb to t.name)
        }
        val scroll = ScrollView(this).apply { addView(box) }
        AlertDialog.Builder(this)
            .setTitle("${server.displayName()} 的工具（勾选=启用）")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                val dis = pairs.filter { !it.first.isChecked }.map { it.second }
                server.disabledTools = dis.joinToString(",")
                Store.saveMcpServers()
                McpClient.invalidate(server.id)
                toast(if (dis.isEmpty()) "已启用全部 ${tools.size} 个工具" else "已启用 ${tools.size - dis.size} 个，禁用 ${dis.size} 个")
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 编辑 ----------------

    private fun showMenu(server: McpServer) {
        val items = arrayOf("测试连接", "查看工具", "编辑", "复制地址", "删除")
        AlertDialog.Builder(this)
            .setTitle(server.displayName())
            .setItems(items) { _, which ->
                when (which) {
                    0 -> testOne(server) { r -> showTestResult(server, r) }
                    1 -> {
                        val cached = toolsCache[server.id]
                        if (cached != null) showToolsDialog(server, cached)
                        else testOne(server) { r -> if (r.ok) showToolsDialog(server, r.tools) }
                    }
                    2 -> showEditor(server)
                    3 -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("mcp", server.url))
                        toast("地址已复制")
                    }
                    else -> confirmDelete(server)
                }
            }
            .show()
    }

    private fun showEditor(existing: McpServer?) {
        val pad = dp(20)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, 0)
        }
        fun label(text: String) = TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@McpActivity, R.color.text_secondary))
            setPadding(0, dp(8), 0, 0)
        }
        val etName = EditText(this).apply {
            hint = "例如：微软文档"; textSize = 14f; setText(existing?.name ?: "")
            inputType = InputType.TYPE_CLASS_TEXT; maxLines = 1
        }
        val etUrl = EditText(this).apply {
            hint = "https://mcp.example.com/mcp"; textSize = 14f; maxLines = 1
            inputType = InputType.TYPE_TEXT_VARIATION_URI; setText(existing?.url ?: "")
        }
        val etHeaders = EditText(this).apply {
            hint = "{\"Authorization\": \"Bearer xxx\"}（可选）"; textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2; maxLines = 4; gravity = Gravity.TOP or Gravity.START
            setText(existing?.headers ?: "")
        }
        val etTimeout = EditText(this).apply {
            hint = "30"; textSize = 14f; maxLines = 1
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((existing?.timeoutSec ?: 30).toString())
        }
        val etDisabled = EditText(this).apply {
            hint = "逗号分隔的工具名，留空表示全部启用"; textSize = 13f; maxLines = 2
            inputType = InputType.TYPE_CLASS_TEXT
            setText(existing?.disabledTools ?: "")
        }
        form.addView(label("名称（决定工具名前缀，建议短一点）")); form.addView(etName)
        form.addView(label("服务器 URL（Streamable HTTP 端点）")); form.addView(etUrl)
        form.addView(label("请求头（JSON，可放 API Key）")); form.addView(etHeaders)
        form.addView(label("超时时间（秒，5~180）")); form.addView(etTimeout)
        form.addView(label("禁用工具（逗号分隔，可留空）")); form.addView(etDisabled)

        val scroll = ScrollView(this).apply { addView(form) }

        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "添加 MCP 服务器" else "编辑 MCP 服务器")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                val name = etName.text.toString().trim()
                val url = etUrl.text.toString().trim()
                val headers = etHeaders.text.toString().trim()
                val timeout = etTimeout.text.toString().trim().toIntOrNull()?.coerceIn(5, 180) ?: 30
                val disabled = etDisabled.text.toString().trim()
                if (url.isBlank()) { toast("URL 不能为空"); return@setPositiveButton }
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    toast("URL 要以 http:// 或 https:// 开头"); return@setPositiveButton
                }
                if (headers.isNotEmpty() && runCatching { JSONObject(headers) }.isFailure) {
                    toast("请求头格式无效，需为 JSON 对象"); return@setPositiveButton
                }
                if (existing == null) {
                    Store.mcpServers.add(
                        McpServer(
                            id = UUID.randomUUID().toString(),
                            name = name, url = url, headers = headers,
                            enabled = true, timeoutSec = timeout, disabledTools = disabled
                        )
                    )
                } else {
                    existing.name = name
                    existing.url = url
                    existing.headers = headers
                    existing.timeoutSec = timeout
                    existing.disabledTools = disabled
                    McpClient.close(existing)
                    status.remove(existing.id)
                }
                Store.saveMcpServers()
                render()
            }
            .setNegativeButton("取消", null)
        if (existing != null) {
            builder.setNeutralButton("删除") { _, _ -> confirmDelete(existing) }
        }
        builder.show()
    }

    private fun confirmDelete(server: McpServer) {
        AlertDialog.Builder(this)
            .setTitle("删除 ${server.displayName()}")
            .setMessage("确定移除该 MCP 服务器？")
            .setPositiveButton("删除") { _, _ ->
                Store.mcpServers.remove(server)
                Store.saveMcpServers()
                McpClient.close(server)
                status.remove(server.id)
                toolsCache.remove(server.id)
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 导入 / 导出 ----------------

    private fun showImport() {
        val et = EditText(this).apply {
            hint = "{\"mcpServers\":{\"名字\":{\"url\":\"https://.../mcp\",\"headers\":{\"Authorization\":\"Bearer xx\"}}}}"
            textSize = 12f
            gravity = Gravity.TOP or Gravity.START
            minLines = 8
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val scroll = ScrollView(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle("导入 MCP 配置")
            .setMessage("支持 Claude/Cursor 的 mcpServers 结构、数组，或单个含 url 的对象。只识别 URL 型（Streamable HTTP），stdio 的 command 型忽略。")
            .setView(scroll)
            .setPositiveButton("导入") { _, _ ->
                val list = runCatching { parseImport(et.text.toString()) }.getOrElse { emptyList() }
                if (list.isEmpty()) { toast("没解析出可用的服务器，检查 URL 字段"); return@setPositiveButton }
                var added = 0
                for (s in list) {
                    if (Store.mcpServers.any { it.url.trim() == s.url.trim() }) continue
                    Store.mcpServers.add(s)
                    added++
                }
                Store.saveMcpServers()
                McpClient.invalidateAll()
                render()
                toast("导入 $added 个（重复的已跳过）")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun parseImport(raw: String): List<McpServer> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<McpServer>()

        fun add(name: String, o: JSONObject) {
            val url = o.optString("url").ifBlank { o.optString("serverUrl") }.trim()
            if (url.isBlank()) return
            val headers = StringBuilder()
            val h = o.optJSONObject("headers")
            if (h != null && h.length() > 0) {
                val obj = JSONObject()
                h.keys().forEach { k -> obj.put(k, h.opt(k)?.toString() ?: "") }
                headers.append(obj.toString())
            } else {
                val hs = o.optString("headers").trim()
                if (hs.startsWith("{")) headers.append(hs)
            }
            val t = o.optInt("timeoutSec", 30).let { if (it <= 0) 30 else it }
            out.add(
                McpServer(
                    name = name.ifBlank { o.optString("name") },
                    url = url, headers = headers.toString(),
                    timeoutSec = t
                )
            )
        }

        if (text.startsWith("[")) {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(o.optString("name"), o)
            }
            return out
        }

        val root = JSONObject(text)
        when (val servers = root.opt("mcpServers")) {
            is JSONObject -> servers.keys().forEach { k ->
                servers.optJSONObject(k)?.let { add(k, it) }
            }
            is JSONArray -> for (i in 0 until servers.length()) {
                val o = servers.optJSONObject(i) ?: continue
                add(o.optString("name"), o)
            }
            else -> {
                if (root.has("url")) add(root.optString("name"), root)
                else root.keys().forEach { k ->
                    root.optJSONObject(k)?.takeIf { it.has("url") }?.let { add(k, it) }
                }
            }
        }
        return out
    }

    private fun exportAll() {
        if (Store.mcpServers.isEmpty()) { toast("还没有服务器"); return }
        val servers = JSONObject()
        Store.mcpServers.forEach { s ->
            val o = JSONObject().put("url", s.url).put("enabled", s.enabled).put("timeoutSec", s.timeoutSec)
            if (s.headers.isNotBlank()) runCatching { o.put("headers", JSONObject(s.headers)) }
            if (s.disabledTools.isNotBlank()) o.put("disabledTools", s.disabledTools)
            servers.put(s.displayName(), o)
        }
        val text = JSONObject().put("mcpServers", servers).toString(2)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("mcp", text))
        AlertDialog.Builder(this)
            .setTitle("已复制到剪贴板")
            .setMessage(text.take(1500))
            .setPositiveButton("好", null)
            .show()
    }
}