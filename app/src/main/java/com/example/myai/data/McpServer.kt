package com.example.myai.data

import org.json.JSONObject
import java.util.UUID

/**
 * 一个 MCP 服务器配置。
 * timeoutSec：单次请求读超时，部分服务器（如查文档、跑代码）响应很慢，默认 30 秒。
 * disabledTools：逗号分隔的工具名清单，用于单独关掉某个工具而不必关掉整个服务器。
 */
data class McpServer(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var url: String = "",
    var headers: String = "",
    var enabled: Boolean = true,
    var timeoutSec: Int = 30,
    var disabledTools: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("url", url)
        .put("headers", headers).put("enabled", enabled)
        .put("timeoutSec", timeoutSec).put("disabledTools", disabledTools)

    /** 名字去掉空白；空名字回退成 URL 主机名，避免全叫 MCP 导致工具名撞车。 */
    fun displayName(): String {
        if (name.isNotBlank()) return name.trim()
        val host = runCatching { java.net.URI(url).host }.getOrNull()
        return host?.takeIf { it.isNotBlank() } ?: "MCP"
    }

    fun disabledSet(): Set<String> =
        disabledTools.split(',', '，', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    companion object {
        fun fromJson(o: JSONObject) = McpServer(
            id = o.optString("id", UUID.randomUUID().toString()),
            name = o.optString("name"),
            url = o.optString("url"),
            headers = o.optString("headers"),
            enabled = o.optBoolean("enabled", true),
            timeoutSec = o.optInt("timeoutSec", 30).let { if (it <= 0) 30 else it },
            disabledTools = o.optString("disabledTools", "")
        )
    }
}