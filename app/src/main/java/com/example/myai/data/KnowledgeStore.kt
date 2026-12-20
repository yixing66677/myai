package com.example.myai.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 手动知识库：每条知识 = knowledge/ 目录下的一个 .md 文件。
 *
 * 同名规则：按「去掉扩展名」的名字判定，xx.txt 与 xx.md 视为同一份知识（导入即覆盖）。
 * 勾选状态按会话独立保存（knowledge_selected.json：sessionId → 名称列表），重启后仍在，
 * 换个会话就是另一套勾选。
 *
 * 注意：knowledge 目录不在 [OwnedFileCleaner] 的清理范围内，删消息/删会话不会误删知识文件。
 */
object KnowledgeStore {

    private const val DIR_NAME = "knowledge"
    private const val SELECT_FILE = "knowledge_selected.json"

    private lateinit var dir: File
    private lateinit var selectFile: File

    data class Item(
        val name: String,
        val path: String,
        val chars: Int,
        val bytes: Long,
        val updatedAt: Long
    )

    fun init(context: Context) {
        dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
        selectFile = File(context.filesDir, SELECT_FILE)
    }

    /** 展示名 → 知识名：去掉目录与最后一个扩展名，清掉首尾空白；xx.txt / xx.md 得到同一个名字。 */
    fun baseName(displayName: String): String {
        val raw = displayName.substringAfterLast('/').substringAfterLast('\\').trim()
        val dot = raw.lastIndexOf('.')
        val base = if (dot > 0) raw.substring(0, dot) else raw
        return base.trim().ifBlank { raw }
    }

    /** 知识名 → 落盘文件名：替换路径非法字符，统一存成 .md（源文件是 txt 也一样）。 */
    private fun fileName(name: String): String {
        val safe = name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().ifBlank { "未命名" }
        return "$safe.md"
    }

    fun fileFor(name: String): File? {
        val target = fileName(name)
        return dir.listFiles()?.firstOrNull { it.isFile && it.name == target }
    }

    fun exists(name: String): Boolean = fileFor(name) != null

    fun read(name: String): String? = fileFor(name)?.let { f ->
        runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun chars(name: String): Int = read(name)?.length ?: 0

    /** 新建或覆盖同名知识，返回落盘文件。 */
    fun write(name: String, text: String): File? = runCatching {
        dir.mkdirs()
        File(dir, fileName(name)).apply { writeText(text, Charsets.UTF_8) }
    }.getOrNull()

    /** 删除知识；顺带把各会话里对它的勾选清掉。 */
    fun delete(name: String): Boolean {
        val ok = fileFor(name)?.let { runCatching { it.delete() }.getOrDefault(false) } ?: false
        if (ok) pruneSelection(name)
        return ok
    }

    fun list(): List<Item> = dir.listFiles()
        ?.filter { it.isFile && it.name.endsWith(".md") }
        ?.mapNotNull { f ->
            val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return@mapNotNull null
            Item(
                name = f.name.removeSuffix(".md"),
                path = f.absolutePath,
                chars = text.length,
                bytes = f.length(),
                updatedAt = f.lastModified()
            )
        }
        ?.sortedByDescending { it.updatedAt }
        ?: emptyList()

    // ---- 勾选（按会话独立） ----

    private fun loadSelection(): JSONObject = runCatching {
        if (selectFile.exists()) JSONObject(selectFile.readText(Charsets.UTF_8)) else JSONObject()
    }.getOrDefault(JSONObject())

    private fun saveSelection(o: JSONObject) = runCatching {
        selectFile.writeText(o.toString(), Charsets.UTF_8)
    }

    private fun namesOf(o: JSONObject, sessionId: String): List<String> {
        val arr = o.optJSONArray(sessionId) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf { s -> s.isNotBlank() } }
    }

    /** 当前会话已勾选的知识；知识文件被删掉的残留名称直接过滤掉。 */
    fun selected(sessionId: String): List<String> =
        namesOf(loadSelection(), sessionId).filter { exists(it) }

    /** 切换勾选，返回切换后的状态（true = 现在已启用）。 */
    fun toggle(sessionId: String, name: String): Boolean {
        val o = loadSelection()
        val cur = namesOf(o, sessionId)
        val next = if (name in cur) cur - name else cur + name
        o.put(sessionId, JSONArray(next))
        saveSelection(o)
        return name in next
    }

    /** 所有会话里去掉对某个知识的勾选（删除知识时用）。 */
    fun pruneSelection(name: String) {
        val o = loadSelection()
        var changed = false
        val keys = o.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val cur = namesOf(o, key)
            if (name in cur) {
                o.put(key, JSONArray(cur - name))
                changed = true
            }
        }
        if (changed) saveSelection(o)
    }
}
