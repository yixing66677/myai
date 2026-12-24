package com.example.myai.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 内置浏览器浏览历史。
 *
 * 单独存 filesDir/browser_history.json，**不加入 [BackupManager] 备份清单**，
 * 系统自动备份/换机迁移的规则里也要显式排除；这样备份、恢复都不会带走浏览历史。
 * 同一个 URL 只保留最新一条，重复访问时更新标题和时间并挪到最前，最多保留 [MAX_ITEMS] 条。
 */
object BrowserHistoryStore {

    private const val FILE_NAME = "browser_history.json"
    private const val MAX_ITEMS = 500

    data class Item(val url: String, val title: String, val time: Long)

    private val lock = Any()
    private var cacheFile: File? = null
    private var cache: MutableList<Item>? = null

    private fun isHttp(url: String): Boolean =
        url.startsWith("http://", true) || url.startsWith("https://", true)

    private fun fileOf(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    private fun load(context: Context): MutableList<Item> {
        val f = fileOf(context)
        cache?.let { if (cacheFile == f) return it }
        val list = ArrayList<Item>()
        runCatching {
            if (f.exists()) {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val url = o.optString("url", "").trim()
                    if (!isHttp(url)) continue
                    val title = o.optString("title", "").trim().take(200).ifBlank { url }
                    val time = o.optLong("time", 0L)
                    list.add(Item(url, title, time))
                }
            }
        }
        list.sortByDescending { it.time }
        cache = list
        cacheFile = f
        return list
    }

    private fun save(context: Context, list: List<Item>) {
        runCatching {
            val arr = JSONArray()
            for (item in list) {
                arr.put(
                    JSONObject()
                        .put("url", item.url)
                        .put("title", item.title)
                        .put("time", item.time)
                )
            }
            fileOf(context).writeText(arr.toString(), Charsets.UTF_8)
        }
    }

    /** 记一次页面访问；同一 URL 去重并移到最前。 */
    fun record(context: Context, url: String, title: String?) {
        val cleanUrl = url.trim()
        if (!isHttp(cleanUrl)) return
        synchronized(lock) {
            val list = load(context)
            val oldTitle = list.firstOrNull { it.url == cleanUrl }?.title.orEmpty()
            list.removeAll { it.url == cleanUrl }
            list.add(
                0,
                Item(
                    url = cleanUrl,
                    title = title.orEmpty().trim().take(200).ifBlank { oldTitle }.ifBlank { cleanUrl },
                    time = System.currentTimeMillis()
                )
            )
            while (list.size > MAX_ITEMS) list.removeAt(list.size - 1)
            save(context, list)
        }
    }

    fun list(context: Context): List<Item> = synchronized(lock) { load(context).toList() }

    fun remove(context: Context, urls: Set<String>) {
        if (urls.isEmpty()) return
        synchronized(lock) {
            val list = load(context)
            if (list.removeAll { it.url in urls }) save(context, list)
        }
    }
}