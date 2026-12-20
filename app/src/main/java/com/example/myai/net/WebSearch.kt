package com.example.myai.net

import com.example.myai.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 联网搜索客户端：把用户问题作为检索词，调用「百度千帆」或「火山豆包」的联网搜索接口，
 * 取回检索结果并整理成一段参考文本，注入到大模型的输入（系统提示词）中，
 * 让不支持联网的本地模型也能获得实时信息。
 *
 * 两家接口（均 POST + application/json + Authorization: Bearer <ApiKey>）：
 *  - 百度千帆 web_search：{messages:[{role,content}], search_source, resource_type_filter}
 *      返回 references[]：title / url / content(摘要)
 *  - 火山豆包 Custom 版：{Query, SearchType:"web", Count, Filter}
 *      返回 Result.WebResults[]：Title / Summary(推荐) / Snippet / Url；错误在 ResponseMetadata.Error
 */
object WebSearch {

    /** 搜索结果：context=注入提示词的参考文本（空表示无可用结果）；error=失败原因；source=来源名；hits=命中条数。 */
    data class Outcome(val source: String, val context: String, val error: String?, val hits: Int = 0)

    private const val BAIDU_DEFAULT = "https://qianfan.baidubce.com/v2/ai_search/chat/completions"
    private const val BAIDU_WEB_DEFAULT = "https://qianfan.baidubce.com/v2/ai_search/web_search"
    private const val VOLC_DEFAULT = "https://open.feedcoopapi.com/search_api/web_search"
    private val MEDIA = "application/json; charset=utf-8".toMediaType()

    /** 最多取回的条数与每条摘要截断长度，控制注入体量、避免挤占上下文。 */
    private const val MAX_ITEMS = 5
    private const val ITEM_SUMMARY_LIMIT = 600

    /**
     * 依据当前启用的联网搜索开关发起检索。两个开关互斥，优先级百度>豆包。
     * 未启用任何开关或检索词为空时返回 null（调用方据此跳过注入，不阻断对话）。
     */
    suspend fun searchIfEnabled(query: String): Outcome? {
        val q = query.trim()
        if (q.isEmpty()) return null
        return when {
            Store.config.webSearchBaiduEnabled ->
                searchBaidu(q, Store.config.webSearchBaiduApi, Store.config.webSearchBaiduKey, Store.config.webSearchBaiduModel, Store.config.webSearchBaiduCount, Store.config.proxy)
            Store.config.webSearchVolcEnabled ->
                searchVolc(q, Store.config.webSearchVolcApi, Store.config.webSearchVolcKey, Store.config.webSearchVolcCount, Store.config.webSearchVolcMaxSnippet, Store.config.proxy)
            else -> null
        }
    }

    // ---- 百度千帆：填模型名=智能搜索生成(chat/completions，调大模型)；留空=普通百度搜索(web_search，不调大模型)----

    private suspend fun searchBaidu(query: String, rawUrl: String, apiKey: String, model: String, count: Int, proxy: String): Outcome =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank()) return@withContext Outcome("百度千帆", "", "未填写百度千帆 ApiKey")
            val n = count.coerceIn(1, 50)
            val useModel = model.trim()
            val smart = useModel.isNotEmpty()   // 填模型名=智能搜索生成；留空=普通网页搜索（不调大模型、走 50次/天额度）
            val defaultUrl = if (smart) BAIDU_DEFAULT else BAIDU_WEB_DEFAULT
            val url = if (rawUrl.isNotBlank() && rawUrl.contains("ai_search")) rawUrl.trim() else defaultUrl
            val body = JSONObject()
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", query.take(500))))
                .put("search_source", "baidu_search_v2")
                .put("resource_type_filter", JSONArray().put(JSONObject().put("type", "web").put("top_k", n)))
            if (smart) body.put("model", useModel).put("stream", false) else body.put("edition", "standard")
            val (json, err) = post(url, apiKey, body.toString(), proxy)
            if (err != null) return@withContext Outcome("百度千帆", "", err)
            if (json == null) return@withContext Outcome("百度千帆", "", "响应解析失败")
            val refs = json.optJSONArray("references")
            val answer = if (smart) json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty().trim() else ""
            val sb = StringBuilder()
            when {
                answer.isNotBlank() -> {
                    sb.append("智能总结：").append(answer)
                    if (refs != null && refs.length() > 0) {
                        sb.append("\n\n参考来源：")
                        for (i in 0 until minOf(refs.length(), n)) {
                            val r = refs.optJSONObject(i) ?: continue
                            val title = r.optString("title")
                            val link = r.optString("url")
                            if (title.isNotBlank()) {
                                sb.append("\n[").append(i + 1).append("] ").append(title)
                                if (link.isNotBlank()) sb.append(" - ").append(link)
                            }
                        }
                    }
                }
                refs != null && refs.length() > 0 -> {
                    // 普通百度搜索：逐条标题+日期+摘要+链接（references 即检索结果）
                    for (i in 0 until minOf(refs.length(), n)) {
                        val r = refs.optJSONObject(i) ?: continue
                        val title = r.optString("title")
                        val content = r.optString("content").ifBlank { r.optString("snippet") }
                        val link = r.optString("url")
                        val date = r.optString("date")
                        sb.append("[").append(i + 1).append("] ").append(title)
                        if (date.isNotBlank()) sb.append("（").append(date).append("）")
                        sb.append("\n")
                        if (content.isNotBlank()) sb.append("    ").append(content.replace("\n", " ").take(ITEM_SUMMARY_LIMIT)).append("\n")
                        if (link.isNotBlank()) sb.append("    链接：").append(link).append("\n")
                    }
                }
                else -> {
                    val code = json.optString("code")
                    val message = json.optString("message")
                    return@withContext Outcome("百度千帆", "", if (code.isNotBlank()) "百度返回错误 $code：$message" else "未检索到结果")
                }
            }
            Outcome("百度千帆", sb.toString().trim(), null, refs?.length() ?: 1)
        }

    // ---- 火山豆包 ----

    private suspend fun searchVolc(query: String, rawUrl: String, apiKey: String, count: Int, maxSnippet: Int, proxy: String): Outcome =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank()) return@withContext Outcome("火山豆包", "", "未填写火山豆包搜索 ApiKey")
            val n = count.coerceIn(1, 20)
            val url = if (rawUrl.contains("web_search")) rawUrl.trim() else VOLC_DEFAULT
            val body = JSONObject()
                .put("Query", query.take(100))
                .put("SearchType", "web")
                .put("Count", n)
                .put("Filter", JSONObject().put("NeedContent", false).put("NeedUrl", true))
            if (maxSnippet > 0) body.put("MaxSnippetLength", maxSnippet.coerceIn(1, 3000))
            val (json, err) = post(url, apiKey, body.toString(), proxy)
            if (err != null) return@withContext Outcome("火山豆包", "", err)
            // 业务错误：ResponseMetadata.Error
            json?.optJSONObject("ResponseMetadata")?.optJSONObject("Error")?.let { e ->
                return@withContext Outcome("火山豆包", "", "接口错误 ${e.optString("Code")}：${e.optString("Message")}")
            }
            val items = json?.optJSONObject("Result")?.optJSONArray("WebResults")
            if (items == null || items.length() == 0)
                return@withContext Outcome("火山豆包", "", "未检索到结果")
            val sb = StringBuilder()
            for (i in 0 until minOf(items.length(), n)) {
                val r = items.optJSONObject(i) ?: continue
                val title = r.optString("Title")
                val summary = r.optString("Summary").ifBlank { r.optString("Snippet") }
                val link = r.optString("Url")
                sb.append("[").append(i + 1).append("] ").append(title).append("\n")
                if (summary.isNotBlank()) sb.append("    ").append(summary.replace("\n", " ").take(ITEM_SUMMARY_LIMIT)).append("\n")
                if (link.isNotBlank()) sb.append("    链接：").append(link).append("\n")
            }
            Outcome("火山豆包", sb.toString().trim(), null, items?.length() ?: 0)
        }

    /** 统一 POST：复用 ChatApi 的代理客户端；返回 (解析后的 JSON, 错误原因)。 */
    private fun post(url: String, apiKey: String, jsonBody: String, proxy: String): Pair<JSONObject?, String?> {
        val client = ChatApi.buildClient(proxy).newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(jsonBody.toRequestBody(MEDIA))
            .build()
        return try {
            client.newCall(request).execute().use { resp ->
                val text = runCatching { resp.body?.string() ?: "" }.getOrDefault("")
                if (!resp.isSuccessful) {
                    val brief = if (text.length > 160) text.substring(0, 160) else text
                    null to "HTTP ${resp.code}：$brief"
                } else {
                    val node = runCatching { JSONObject(text) }.getOrNull()
                    if (node == null) null to "响应解析失败" else node to null
                }
            }
        } catch (e: Exception) {
            null to ("无法连接搜索服务：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    /** 把检索结果包装成注入系统提示词的参考段落；context 为空则返回空串（不注入）。 */
    fun buildPromptSection(outcome: Outcome?): String {
        if (outcome == null || outcome.context.isBlank()) return ""
        return "\n\n【实时联网搜索结果（来源：${outcome.source}）】以下是刚刚联网检索到的、关于本问题的最新实时资料，" +
                "请务必依据这些资料作答，直接给出其中的最新信息（如实时数据、最新进展等），不要再声称无法获取实时信息或训练数据已过期。\n" +
                outcome.context
    }
}
