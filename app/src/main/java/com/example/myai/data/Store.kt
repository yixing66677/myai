package com.example.myai.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 配置与会话持久化（对应 PC 版程序目录下的三个 JSON 文件，安卓版放在应用私有目录）：
 *   model_list.json —— 模型列表
 *   config.json     —— 全局设置（系统提示词 + 代理）
 *   sessions.json   —— 最近任务（上限 100 条，按更新时间倒序）
 * 文件损坏时重置为空，绝不崩溃。
 */
object Store {
    private lateinit var dir: File

    /** 供无界面组件（如浏览器技能后台抓取）创建 WebView 使用的应用级 Context。 */
    var appContext: Context? = null
        private set

    /** 进程内只加载一次：各 Activity 共享同一份内存数据，避免重复读盘替换对象导致引用脱钩。 */
    private var initialized = false

    val models = mutableListOf<ModelConfig>()
    var config = AppConfig()
    val sessions = mutableListOf<Session>()
    val mcpServers = mutableListOf<McpServer>()

    fun init(context: Context) {
        appContext = context.applicationContext
        if (initialized) return
        initialized = true
        dir = context.filesDir
        loadModels()
        loadConfig()
        loadSessions()
        loadMcpServers()
        Artifacts.init(context)
    }

    /**
     * 从备份恢复文件后必须走这里：init 有 initialized 守卫，进程内第二次调用直接返回，
     * 内存里还是恢复前的旧数据，随后任何一次 saveXxx 都会把旧数据写回去覆盖刚恢复的文件。
     */
    fun reload(context: Context) {
        initialized = false
        init(context)
    }

    private fun file(name: String) = File(dir, name)

    // ---- 模型列表 ----

    private fun loadModels() {
        models.clear()
        try {
            val f = file("model_list.json")
            if (f.exists()) {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) models.add(ModelConfig.fromJson(arr.getJSONObject(i)))
            }
        } catch (_: Exception) {
            models.clear()
            runCatching { file("model_list.json").delete() }
        }
    }

    fun saveModels() {
        runCatching {
            val arr = JSONArray()
            models.forEach { arr.put(it.toJson()) }
            file("model_list.json").writeText(arr.toString(2), Charsets.UTF_8)
        }
    }

    // ---- 全局设置 ----

    private fun loadConfig() {
        config = try {
            val f = file("config.json")
            if (f.exists()) AppConfig.fromJson(JSONObject(f.readText(Charsets.UTF_8))) else AppConfig()
        } catch (_: Exception) {
            AppConfig()
        }
    }

    fun saveConfig() {
        runCatching { file("config.json").writeText(config.toJson().toString(2), Charsets.UTF_8) }
    }

    // ---- 会话 ----

    private fun loadSessions() {
        sessions.clear()
        try {
            val f = file("sessions.json")
            if (f.exists()) {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    // 单条坏数据不该拖垮整个列表
                    runCatching { Session.fromJson(arr.getJSONObject(i)) }
                        .getOrNull()?.let { sessions.add(it) }
                }
            }
        } catch (_: Exception) {
            sessions.clear()
            // 不删原文件：改名留档，万一以后要人工抢救还能捞回来
            runCatching { file("sessions.json").renameTo(file("sessions.json.bad")) }
        }
        sortSessions()
    }

    fun saveSessions() {
        sortSessions()
        // 上限 100 条时先挤掉最旧的「未归档」会话：归档是用户主动留档的内容，不该被日常聊天顶出去
        var overflow = sessions.size - 100
        if (overflow > 0) {
            sessions.filter { !it.archived }
                .sortedBy { it.updatedAt }
                .take(overflow)
                .forEach { sessions.remove(it) }
            overflow = sessions.size - 100
            if (overflow > 0) sessions.subList(100, sessions.size).clear()
        }
        runCatching {
            val arr = JSONArray()
            sessions.forEach { arr.put(it.toJson()) }
            file("sessions.json").writeText(arr.toString(2), Charsets.UTF_8)
        }
    }

    /** 按”置顶优先 + 最近使用倒序”排列。 */
    fun sortSessions() {
        sessions.sortWith(compareByDescending<Session> { it.pinned }.thenByDescending { it.updatedAt })
    }

    fun findSession(id: String): Session? = sessions.firstOrNull { it.id == id }

    // ---- MCP 服务器 ----

    private fun loadMcpServers() {
        mcpServers.clear()
        try {
            val f = file("mcp_servers.json")
            if (f.exists()) {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) mcpServers.add(McpServer.fromJson(arr.getJSONObject(i)))
            }
        } catch (_: Exception) {
            mcpServers.clear()
            runCatching { file("mcp_servers.json").delete() }
        }
    }

    fun saveMcpServers() {
        runCatching {
            val arr = JSONArray()
            mcpServers.forEach { arr.put(it.toJson()) }
            file("mcp_servers.json").writeText(arr.toString(2), Charsets.UTF_8)
        }
    }
}
