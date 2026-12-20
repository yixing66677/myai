package com.example.myai.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 对话产物：模型生成/改过的 txt、html 文件。
 *
 * 动机：这类文件以前只以「聊天气泡里的代码块」存在，模型想把第 6 行删掉就得把整篇重写一遍，
 * 既费 token 又容易改坏别的地方。这里把内容落到一个带 id 的产物里，模型只需要读行号、
 * 按行做增删改；每次改动生成一条 [Edit]（只存红删绿增的展示行，不存两份全文），
 * 聊天里那一行「+7 −9」点开就是这条记录。
 *
 * 存储（应用私有目录）：
 *   artifacts.json         —— 产物列表，只放元数据（id/名字/类型/行数/字符数/会话）
 *   artifacts/<id>.txt     —— 每个产物的正文，一个文件一份
 *   artifact_edits.json    —— 最近的改动记录索引，最多 [MAX_EDITS] 条
 *   artifact_edits/<id>.diff        —— 这条改动的展示行（+/-），点开就是它
 *   artifact_edits/<id>.before.txt  —— 这条改动之前的全文，回退用
 */
object Artifacts {

    /** 单个产物正文上限：正文单独存文件，这里只是防手滑（2000 万字符≈几十万行），正常文件碰不到。 */
    private const val MAX_CONTENT_DEFAULT = 20_000_000

    /** 产物条数上限：超了先删最旧的自动收集产物。 */
    private const val MAX_ARTIFACTS_DEFAULT = 300

    /** 单个产物正文上限：高级设置里可改，默认 [MAX_CONTENT_DEFAULT]。 */
    private fun maxChars(): Int = runCatching {
        Store.config.artifactMaxChars.coerceIn(10_000, 200_000_000)
    }.getOrDefault(MAX_CONTENT_DEFAULT)

    /** 产物条数上限：高级设置里可改，默认 [MAX_ARTIFACTS_DEFAULT]。 */
    private fun maxArtifacts(): Int = runCatching {
        Store.config.artifactMaxCount.coerceIn(20, 5_000)
    }.getOrDefault(MAX_ARTIFACTS_DEFAULT)

    /**
     * 认作文本文件的语言标记（代码块 ``` 后面的那个词，已转小写）。
     * 只收这些：其它标记多半是图表/日志/命令输出，不是一份可以按行维护的文件。
     */
    private val FILE_LANGS = setOf(
        // 文档类
        "html", "htm", "xhtml", "xml", "svg", "md", "markdown", "txt", "text", "plain", "plaintext",
        "csv", "tsv", "rtf", "tex", "org", "rst",
        // 样式 / 数据 / 配置
        "css", "scss", "sass", "less", "json", "jsonc", "json5", "yaml", "yml", "toml", "ini",
        "conf", "config", "properties", "env", "gitignore", "gradle", "editorconfig", "lock",
        // 前端脚本
        "js", "javascript", "jsx", "mjs", "cjs", "ts", "typescript", "tsx", "vue", "svelte",
        // 后端 / 通用语言
        "py", "python", "java", "kt", "kotlin", "kts", "c", "h", "cpp", "c++", "cc", "hpp", "cs",
        "csharp", "go", "golang", "rs", "rust", "php", "rb", "ruby", "swift", "lua", "pl", "perl",
        "dart", "scala", "r", "m", "mm", "groovy", "clj", "hs", "sql", "graphql", "proto",
        // 脚本 / 构建
        "sh", "bash", "zsh", "bat", "cmd", "ps1", "powershell", "makefile", "cmake", "dockerfile",
        "nginx", "htaccess", "asm", "vbs"
    )

    /** 常见写法归一，避免同一类型散成 javascript/js、python/py 两套扩展名。 */
    private val LANG_ALIAS = mapOf(
        "htm" to "html", "xhtml" to "html",
        "text" to "txt", "plain" to "txt", "plaintext" to "txt",
        "markdown" to "md",
        "javascript" to "js", "jsx" to "js", "mjs" to "js", "cjs" to "js",
        "typescript" to "ts", "tsx" to "ts",
        "yml" to "yaml", "jsonc" to "json", "json5" to "json",
        "python" to "py",
        "kotlin" to "kt", "kts" to "kt",
        "c++" to "cpp", "cc" to "cpp", "hpp" to "cpp",
        "csharp" to "cs",
        "golang" to "go", "rust" to "rs", "ruby" to "rb", "perl" to "pl",
        "powershell" to "ps1", "bash" to "sh", "zsh" to "sh", "cmd" to "bat"
    )

    /** 改动记录保留条数上限（再老的记录聊天里点开会提示「记录已清理」）。 */
    private const val MAX_EDITS = 200

    /** 所有改动记录加起来最多存多少行 / 多少旧全文（都是独立文件）：超了从最旧的开始淘汰，防止无限占盘。 */
    private const val MAX_TOTAL_ROWS = 200_000
    private const val MAX_TOTAL_BEFORE = 64_000_000

    /**
     * 产物：正文单独存一个文件（files/artifacts/<id>.txt），JSON 里只放元数据。
     * 这样十万行的文件也不会撑爆一个 JSON，读列表也不用把正文全加载进内存。
     */
    class Artifact(
        var id: String,
        var name: String,
        /** html / txt 等扩展名，决定查看页有没有「预览」入口。 */
        var lang: String,
        var created: Long,
        var updated: Long,
        /** 来源会话 id（按对话隔离）。 */
        var conv: String,
        /** auto=自动收集的代码块；tool=模型主动保存；attach=用户附件同步进来的副本。 */
        var src: String,
        /** 来自附件的产物记下原文件 URI，「写回原文件」直接覆盖它；其它产物为空。 */
        var origin: String = "",
        /** 正文行数 / 字数：写在 JSON 里，列表直接用，不必读正文。 */
        var lineTotal: Int = 0,
        var charTotal: Int = 0,
        /** 正文指纹：自动收集去重靠它，不必读正文。 */
        var hash: String = ""
    ) {
        private var cache: String? = null

        var content: String
            get() = cache ?: readBody(id).also { cache = it }
            set(v) {
                cache = v
                charTotal = v.length
                lineTotal = if (v.isEmpty()) 0 else v.count { it == '\n' } + 1
                hash = hashOf(v)
                writeBody(id, v)
            }

        val lines: Int get() = lineTotal
        val chars: Int get() = charTotal

        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("name", name).put("lang", lang)
            .put("created", created).put("updated", updated).put("conv", conv).put("src", src)
            .put("origin", origin).put("lines", lineTotal).put("chars", charTotal).put("hash", hash)

        companion object {
            fun fromJson(o: JSONObject) = Artifact(
                id = o.optString("id"),
                name = o.optString("name"),
                lang = o.optString("lang", "txt"),
                created = o.optLong("created"),
                updated = o.optLong("updated"),
                conv = o.optString("conv"),
                src = o.optString("src", "tool"),
                origin = o.optString("origin"),
                lineTotal = o.optInt("lines"),
                charTotal = o.optInt("chars"),
                hash = o.optString("hash")
            )
        }
    }

    /**
     * 展示行：'-' 删除（红）、'+' 新增（绿）、' ' 上下文、'…' 两段改动之间的省略。
     * [no] 是「改动前」的行号（'+' 行为 0 = 原来没有这行），[no2] 是「改动后」的行号（'-' 行为 0 = 改完没有这行）。
     */
    /** 编辑过程中跟踪行身份：orig = 本次调用开始时它在原文里的行号（0 = 这次新插入的行）。 */
    class Cell(var text: String, val orig: Int)

    data class Row(val kind: String, val no: Int, val text: String, val no2: Int = 0) {
        /** 只在本次编辑里用来算改后行号，不进日志。 */
        var cell: Cell? = null

        fun toJson(): JSONObject = JSONObject().put("k", kind).put("n", no).put("n2", no2).put("t", text)
        companion object {
            fun fromJson(o: JSONObject) = Row(o.optString("k", " "), o.optInt("n"), o.optString("t"), o.optInt("n2"))
        }
    }

    data class Edit(
        val id: String,
        val artId: String,
        val name: String,
        val ts: Long,
        val add: Int,
        val del: Int,
        /** 展示行条数（正文行存在独立文件里，不塞 JSON）。 */
        var rowCount: Int = 0,
        /** 改动前全文的字符数；0 表示旧全文已清理、不能回退。 */
        var beforeChars: Int = 0,
        /** 能不能回退（老记录没存旧全文时为 false）。 */
        var undoable: Boolean = false,
        /** 已经回退过，不能重复回退。 */
        var undone: Boolean = false,
        /** 改动前全文在 <产物id>.undo 里的字节偏移与长度（-1 表示没存）。 */
        var off: Long = -1L,
        var len: Int = 0
    ) {
        /** 展示行缓存（第一次用到时从 <产物id>.log 对应块读进来）。 */
        var rowsCache: List<Row> = emptyList()
        /** 改动前全文缓存。 */
        var beforeCache: String = ""

        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("art", artId).put("name", name).put("ts", ts)
            .put("add", add).put("del", del).put("rows_n", rowCount)
            .put("before_n", beforeChars).put("undoable", undoable).put("undone", undone)
            .put("off", off).put("len", len)

        companion object {
            fun fromJson(o: JSONObject): Edit = Edit(
                id = o.optString("id"), artId = o.optString("art"), name = o.optString("name"),
                ts = o.optLong("ts"), add = o.optInt("add"), del = o.optInt("del"),
                rowCount = o.optInt("rows_n", 0),
                beforeChars = o.optInt("before_n", 0),
                undoable = o.optBoolean("undoable", false),
                undone = o.optBoolean("undone", false),
                off = o.optLong("off", -1L), len = o.optInt("len", 0)
            )
        }
    }

    /** 行级操作：del=删、ins=插入、rep=替换。line 一律 1 起，按「执行到这一步时的文档」计。 */
    /**
     * 一条行操作。[type]=del/ins/rep 用 [line]/[count]/[text]；
     * [type]=sub 用 [find]/[to]/[expect]（字面批量替换，不跨行）。
     */
    data class Op(
        val type: String,
        val line: Int = 0,
        val count: Int = 1,
        val text: String = "",
        val find: String = "",
        val to: String = "",
        val expect: Int = 0
    )

    /** 行操作结果：成功带新产物与改动记录，失败只有 error。 */
    class ApplyResult(val art: Artifact?, val edit: Edit?, val error: String?)

    private var file: File? = null
    private var editFile: File? = null
    /** 正文目录：每个产物一个 <id>.txt，不再塞进一个 JSON。 */
    private var bodyDir: File? = null
    /** 改动记录目录：每条改动两个文件——<id>.diff（展示行）、<id>.before.txt（改动前全文）。 */
    private var editDir: File? = null
    private val items = ArrayList<Artifact>()
    private val editList = ArrayList<Edit>()
    private var loaded = false

    /**
     * 当前会话 id。产物按会话隔离：列表、模型工具（save/list/read/edit）都只看这个会话的产物。
     * MainActivity 在新建/打开会话时同步它。
     */
    @Volatile
    var currentConv: String = ""

    fun init(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val dir = context.applicationContext.filesDir
            file = File(dir, "artifacts.json")
            editFile = File(dir, "artifact_edits.json")
            bodyDir = File(dir, "artifacts").apply { if (!exists()) mkdirs() }
            editDir = File(dir, "artifact_edits").apply { if (!exists()) mkdirs() }
            loadArtifacts()
            loadEdits()
            loaded = true
        }
    }

    // ---- 读写盘 ----

    private fun bodyFile(id: String): File? = bodyDir?.let { File(it, "$id.txt") }

    private fun readBody(id: String): String = runCatching {
        val f = bodyFile(id) ?: return ""
        if (f.exists()) f.readText(Charsets.UTF_8) else ""
    }.getOrDefault("")

    private fun writeBody(id: String, text: String) {
        runCatching {
            val dir = bodyDir ?: return
            if (!dir.exists()) dir.mkdirs()
            File(dir, "$id.txt").writeText(text, Charsets.UTF_8)
        }
    }

    private fun deleteBody(id: String) {
        runCatching { bodyFile(id)?.let { if (it.exists()) it.delete() } }
    }

    // ---- 改动记录的独立文件（一个产物一套，不是一个改动一套） ----

    /** 改动日志：<产物id>.log，所有改动按时间追加，每块以 `#editId ts +add -del rows` 开头、`#end` 结尾。 */
    private fun logFile(artId: String): File? = editDir?.let { File(it, "$artId.log") }

    /** 回退用的旧全文池：<产物id>.undo，按字节偏移切片，一条改动只记 off/len。 */
    private fun undoFile(artId: String): File? = editDir?.let { File(it, "$artId.undo") }

    /** 把一条改动追加进该产物的改动日志。 */
    private fun appendDiff(e: Edit, rows: List<Row>) {
        runCatching {
            val f = logFile(e.artId) ?: return
            f.appendText(buildString {
                append('#').append(e.id).append('\t').append(e.ts).append('\t').append(e.add)
                append('\t').append(e.del).append('\t').append(rows.size).append('\n')
                rows.forEach {
                    append(it.kind).append('\t').append(it.no).append('\t').append(it.no2)
                        .append('\t').append(it.text).append('\n')
                }
                append("#end\n")
            }, Charsets.UTF_8)
        }
    }

    /** 从该产物的改动日志里取出某条改动的展示行（只读一次，之后缓存在 Edit 里）。 */
    @Synchronized
    fun rowsOf(e: Edit): List<Row> {
        if (e.rowsCache.isNotEmpty() || e.rowCount == 0) return e.rowsCache
        val list = runCatching {
            val f = logFile(e.artId) ?: return emptyList()
            if (!f.exists()) return emptyList()
            val head = "#${e.id}\t"
            var inside = false
            val out = ArrayList<Row>(e.rowCount)
            f.forEachLine(Charsets.UTF_8) { line ->
                if (!inside) {
                    if (line.startsWith(head)) inside = true
                } else if (line == "#end") {
                    return@forEachLine
                } else {
                    val p = line.split('\t', limit = 4)
                    if (p.size >= 3) {
                        // 老日志是 3 列（kind / 行号 / 正文），新日志是 4 列（多一个「改动后行号」）
                        if (p.size == 4) out.add(Row(p[0].ifEmpty { " " }, p[1].toIntOrNull() ?: 0, p[3], p[2].toIntOrNull() ?: 0))
                        else {
                            // 老日志只有一列行号，且 '+' 行那一列本来就是「改动后」的号，挪到右列才对
                            val k = p[0].ifEmpty { " " }
                            val n = p[1].toIntOrNull() ?: 0
                            out.add(if (k == "+") Row(k, 0, p[2], n) else Row(k, n, p[2], n))
                        }
                    }
                }
            }
            out
        }.getOrDefault(emptyList())
        e.rowsCache = list
        return list
    }

    /** 读改动前全文（回退用）；切片已被清理时返回空串。 */
    @Synchronized
    fun beforeOf(e: Edit): String {
        if (e.beforeCache.isNotEmpty() || e.beforeChars == 0 || e.off < 0) return e.beforeCache
        val s = runCatching {
            val f = undoFile(e.artId) ?: return ""
            if (!f.exists()) return ""
            java.io.RandomAccessFile(f, "r").use { raf ->
                if (e.off + e.len > raf.length()) return@use ""
                val buf = ByteArray(e.len)
                raf.seek(e.off)
                raf.readFully(buf)
                String(buf, Charsets.UTF_8)
            }
        }.getOrDefault("")
        e.beforeCache = s
        return s
    }

    /** 把一条改动的旧全文追加到旧全文池，返回字节偏移。 */
    private fun appendBefore(artId: String, text: String): Long {
        return runCatching {
            val f = undoFile(artId) ?: return -1L
            val bytes = text.toByteArray(Charsets.UTF_8)
            val off = if (f.exists()) f.length() else 0L
            java.io.FileOutputStream(f, true).use { it.write(bytes) }
            off
        }.getOrDefault(-1L)
    }

    /**
     * 重写旧全文池：只保留还有 beforeChars 的改动，顺带更新每条的 off。
     * 只在超预算清掉旧全文后调一次（不常发生），平时都是直接追加。
     */
    private fun compactUndo(artId: String) {
        runCatching {
            val list = editList.filter { it.artId == artId && it.beforeChars > 0 }
            val f = undoFile(artId) ?: return
            if (list.isEmpty()) {
                if (f.exists()) f.delete()
                return
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            val buf = java.io.ByteArrayOutputStream()
            list.forEach { e ->
                val text = beforeOf(e)
                e.off = buf.size().toLong()
                e.len = text.toByteArray(Charsets.UTF_8).size
                buf.write(text.toByteArray(Charsets.UTF_8))
            }
            tmp.writeBytes(buf.toByteArray())
            if (f.exists()) f.delete()
            tmp.renameTo(f)
        }
    }

    private fun deleteEditFiles(artId: String) {
        runCatching { logFile(artId)?.let { if (it.exists()) it.delete() } }
        runCatching { undoFile(artId)?.let { if (it.exists()) it.delete() } }
    }

    private fun loadArtifacts() {
        items.clear()
        val f = file ?: return
        var migrated = false
        try {
            if (f.exists()) {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    runCatching {
                        val a = Artifact.fromJson(o)
                        // 老版本把正文塞在 JSON 的 content 里：搬进独立文件后从 JSON 里去掉
                        if (o.has("content")) {
                            val legacy = o.optString("content")
                            if (legacy.isNotEmpty() && (a.charTotal == 0 || a.charTotal != legacy.length)) {
                                a.content = legacy
                                migrated = true
                            }
                        }
                        items.add(a)
                    }
                }
            }
        } catch (_: Exception) {
            items.clear()
            runCatching { f.delete() }
        }
        if (migrated) saveArtifacts()
    }

    private fun saveArtifacts() {
        runCatching {
            val arr = JSONArray()
            items.forEach { arr.put(it.toJson()) }
            file?.writeText(arr.toString(), Charsets.UTF_8)
        }
    }

    private fun loadEdits() {
        editList.clear()
        val f = editFile ?: return
        try {
            if (f.exists()) {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    runCatching {
                        val o = arr.getJSONObject(i)
                        val e = Edit.fromJson(o)
                        // 老版本把展示行、旧全文直接塞在 JSON 里：搬到「一个产物一个日志」，避免历史改动点开是空白
                        if (o.has("rows")) {
                            val rows = ArrayList<Row>()
                            o.optJSONArray("rows")?.let { ra ->
                                for (k in 0 until ra.length()) ra.optJSONObject(k)?.let { rows.add(Row.fromJson(it)) }
                            }
                            if (rows.isNotEmpty()) {
                                e.rowsCache = rows
                                e.rowCount = rows.size
                                appendDiff(e, rows)
                            }
                        }
                        if (o.has("before")) {
                            val b = o.optString("before")
                            if (b.isNotEmpty()) {
                                e.beforeCache = b
                                e.beforeChars = b.length
                                e.undoable = true
                                e.off = appendBefore(e.artId, b)
                                e.len = b.toByteArray(Charsets.UTF_8).size
                            }
                        }
                        editList.add(e)
                    }
                }
                saveEdits()
            }
        } catch (_: Exception) {
            editList.clear()
            runCatching { f.delete() }
        }
    }

    private fun saveEdits() {
        runCatching {
            val arr = JSONArray()
            editList.forEach { arr.put(it.toJson()) }
            editFile?.writeText(arr.toString(), Charsets.UTF_8)
        }
    }

    // ---- 查询 ----

    /** [conv] 传会话 id 时只返回该会话的产物；传 null 返回全部（导出/调试用）。 */
    @Synchronized
    fun all(conv: String? = null): List<Artifact> {
        val src = if (conv == null) items else items.filter { it.conv == conv }
        return src.sortedByDescending { it.updated }
    }

    @Synchronized
    fun get(id: String): Artifact? = items.firstOrNull { it.id == id }

    @Synchronized
    fun edit(id: String): Edit? = editList.firstOrNull { it.id == id }

    @Synchronized
    fun count(): Int = items.size

    // ---- 新建 / 覆盖 ----

    /**
     * 新建产物。同名已存在时**不覆盖**，而是改名加后缀——覆盖会把用户原来那份悄悄吃掉，
     * 模型想改已有产物就该走 [applyEdit]。
     */
    @Synchronized
    fun create(name: String, lang: String, content: String, conv: String, src: String): ApplyResult {
        if (content.length > maxChars()) {
            return ApplyResult(null, null, "内容太长（${content.length} 字符），单个产物上限 ${maxChars()} 字符（可在高级设置调整）；请精简或拆成多个文件")
        }
        val base = cleanName(name, lang)
        val finalName = uniqueName(base, conv)
        val now = System.currentTimeMillis()
        val art = Artifact(
            id = newId(), name = finalName, lang = normLang(lang, content),
            created = now, updated = now, conv = conv, src = src
        )
        art.content = content
        items.add(art)
        trimArtifacts()
        saveArtifacts()
        return ApplyResult(art, null, null)
    }

    /**
     * 用户附加的文本文件同步进产物（副本）：模型可以直接按行改、列表里能预览/导出。
     * 同对话里已有同名产物时更新成最新内容（用户重新附加了改过的版本），不再建第二份。
     * 不是文本类型的附件（pdf、docx、图片等）直接跳过。
     */
    @Synchronized
    fun importText(name: String, text: String, conv: String, origin: String = ""): Artifact? {
        if (text.isBlank() || text.length > maxChars()) return null
        val ext = name.substringAfterLast('.', "").lowercase()
        if (!FILE_LANGS.contains(ext)) return null
        // 先按「原文件地址」认人：同一次/多轮附加同一个文件就更新同一份副本；
        // 两个不同的文件恰好同名（比如两份 index.html）时靠这一条才不会互相覆盖。
        val exist = (if (origin.isNotBlank()) items.firstOrNull { it.conv == conv && it.origin == origin } else null)
            ?: items.firstOrNull { it.conv == conv && it.origin.isBlank() && it.name == cleanName(name, ext) }
        if (exist != null) {
            if (exist.content != text) {
                exist.content = text
                exist.updated = System.currentTimeMillis()
            }
            if (origin.isNotBlank() && exist.origin.isBlank()) exist.origin = origin
            saveArtifacts()
            return exist
        }
        val r = create(name, ext, text, conv, "attach")
        r.art?.let { it.origin = origin; saveArtifacts() }
        return r.art
    }

    /** 按名字找本会话的产物（cleanName 归一后比较），给 artifact_save 判断「同名就整份替换」。 */
    @Synchronized
    fun findByName(conv: String, name: String): Artifact? {
        if (conv.isBlank()) return null
        val ext = name.substringAfterLast('.', "").lowercase()
        val cleaned = cleanName(name, ext)
        return items.firstOrNull { it.conv == conv && it.name == cleaned }
            ?: items.firstOrNull { it.conv == conv && it.name.equals(name, ignoreCase = true) }
    }

    /** 文件名是不是产物支持的文本类型（附件同步时先筛一遍，别把 pdf/docx 也搬进来）。 */
    fun isTextFileName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext.isNotEmpty() && FILE_LANGS.contains(ext)
    }

    /**
     * 用新内容整体替换（模型明确要“重写全文”时用）。会记一条改动，diff 里旧行全红、新行全绿。
     * 想改几行请优先用 [applyEdit]。
     */
    @Synchronized
    fun replace(id: String, content: String): ApplyResult {
        if (content.length > maxChars()) {
            return ApplyResult(null, null, "内容太长（${content.length} 字符），单个产物上限 ${maxChars()} 字符")
        }
        val art = get(id) ?: return ApplyResult(null, null, "找不到产物 $id")
        val oldLines = splitLines(art.content)
        val newLines = splitLines(content)
        val rows = ArrayList<Row>()
        var del = 0
        var add = 0
        for (i in oldLines.indices) {
            rows.add(Row("-", i + 1, oldLines[i], 0)); del++
        }
        for (i in newLines.indices) {
            rows.add(Row("+", 0, newLines[i], i + 1)); add++
        }
        val edit = recordEdit(art, rows, add, del)
        art.content = content
        art.updated = System.currentTimeMillis()
        saveArtifacts()
        return ApplyResult(art, edit, null)
    }

    // ---- 行级编辑 ----

    /** 按 ops 顺序改行号：每条 op 的行号都按「前面几条已经改完」的文档算，跟模型读到的行号一致。 */
    @Synchronized
    fun applyEdit(id: String, ops: List<Op>): ApplyResult {
        val art = get(id) ?: return ApplyResult(null, null, "找不到产物 $id（可能已被删除），先用 artifact_list 看现有产物")
        if (ops.isEmpty()) return ApplyResult(art, null, "ops 为空，没有要做的事")
        // 每行都带一个身份：改完后靠身份反查它在新文档里排第几，
        // 右列行号因此永远是「改完后的行号」，不会因为中间删过增过就算歪。
        val lines = ArrayList<Cell>()
        splitLines(art.content).forEachIndexed { i, s -> lines.add(Cell(s, i + 1)) }
        val rows = ArrayList<Row>()
        var add = 0
        var del = 0

        fun ctxRow(c: Cell): Row = Row(" ", c.orig, c.text).also { it.cell = c }

        for ((idx, op) in ops.withIndex()) {
            when (op.type) {
                "del" -> {
                    val start = op.line
                    val cnt = op.count.coerceAtLeast(1)
                    if (start < 1 || start > lines.size) {
                        return ApplyResult(art, null, "第 ${idx + 1} 个操作删第 $start 行，但文档只有 ${lines.size} 行")
                    }
                    val end = (start - 1 + cnt).coerceAtMost(lines.size)
                    if (start > 1) rows.add(ctxRow(lines[start - 2]))
                    for (k in start - 1 until end) {
                        val c = lines[k]
                        rows.add(Row("-", if (c.orig > 0) c.orig else k + 1, c.text).also { it.cell = c })
                    }
                    del += end - start + 1
                    repeat(end - start + 1) { lines.removeAt(start - 1) }
                    if (start - 1 < lines.size) rows.add(ctxRow(lines[start - 1]))
                }
                "ins" -> {
                    val pos = op.line
                    if (pos < 1 || pos > lines.size + 1) {
                        return ApplyResult(art, null, "第 ${idx + 1} 个操作在第 $pos 行前插入，但文档只有 ${lines.size} 行（插到末尾用 ${lines.size + 1}）")
                    }
                    if (pos > 1) rows.add(ctxRow(lines[pos - 2]))
                    val newCells = ArrayList<Cell>()
                    op.text.split("\n").forEach { s -> newCells.add(Cell(s, 0)) }
                    for (c in newCells) rows.add(Row("+", 0, c.text).also { it.cell = c })
                    lines.addAll(pos - 1, newCells)
                    add += newCells.size
                    val tail = pos - 1 + newCells.size
                    if (tail < lines.size) rows.add(ctxRow(lines[tail]))
                }
                "rep" -> {
                    val start = op.line
                    val cnt = op.count.coerceAtLeast(1)
                    if (start < 1 || start > lines.size) {
                        return ApplyResult(art, null, "第 ${idx + 1} 个操作替换第 $start 行，但文档只有 ${lines.size} 行")
                    }
                    val end = (start - 1 + cnt).coerceAtMost(lines.size)
                    if (start > 1) rows.add(ctxRow(lines[start - 2]))
                    for (k in start - 1 until end) {
                        val c = lines[k]
                        rows.add(Row("-", if (c.orig > 0) c.orig else k + 1, c.text).also { it.cell = c })
                    }
                    val newCells = ArrayList<Cell>()
                    op.text.split("\n").forEach { s -> newCells.add(Cell(s, 0)) }
                    for (c in newCells) rows.add(Row("+", 0, c.text).also { it.cell = c })
                    del += end - start + 1
                    add += newCells.size
                    repeat(end - start + 1) { lines.removeAt(start - 1) }
                    lines.addAll(start - 1, newCells)
                    val tail = start - 1 + newCells.size
                    if (tail < lines.size) rows.add(ctxRow(lines[tail]))
                }
                "sub" -> {
                    // 字面批量替换：只认原样文本、只在本行内换、换掉该行里所有出现
                    val find = op.find
                    if (find.isEmpty()) return ApplyResult(art, null, "第 ${idx + 1} 个操作（sub）需要 find：要替换的原文片段")
                    if (find.contains("\n")) return ApplyResult(art, null, "第 ${idx + 1} 个操作（sub）的 find 不能跨行，跨行的改动请用 rep")
                    val cap = Store.config.artifactSubMax.coerceIn(10, 100_000)
                    var hits = 0
                    val hitLines = ArrayList<Int>()
                    for (i in lines.indices) {
                        val c = lines[i]
                        if (!c.text.contains(find)) continue
                        val oldText = c.text
                        val newText = oldText.replace(find, op.to)
                        val n = countOf(oldText, find)
                        hits += n
                        if (hits > cap) {
                            return ApplyResult(art, null, "第 ${idx + 1} 个操作（sub）命中超过 $cap 处（上限可在高级设置里调）：把 find 写长一点再试，或改用 rep 只改指定行")
                        }
                        hitLines.add(if (c.orig > 0) c.orig else 0)
                        val nc = Cell(newText, c.orig)
                        lines[i] = nc
                        rows.add(Row("-", if (c.orig > 0) c.orig else 0, oldText).also { it.cell = c })
                        rows.add(Row("+", 0, newText).also { it.cell = nc })
                        del++
                        add++
                    }
                    if (hits == 0) {
                        return ApplyResult(art, null, "第 ${idx + 1} 个操作（sub）没找到「$find」，一个字都没改；先用 artifact_find 搜一下真实写法")
                    }
                    if (op.expect <= 0) {
                        // 没写 expect：数量大就先不落盘，让模型拿着真实数量确认一次，省得它瞎猜
                        val need = Store.config.artifactSubConfirm.coerceIn(1, 100_000)
                        if (hits > need) {
                            val sample = hitLines.take(8).joinToString("、")
                            return ApplyResult(art, null, "第 ${idx + 1} 个操作（sub）会改 ${hitLines.size} 行、共 $hits 处，超过确认阈值 $need 处（高级设置可调），这次没有改动。确认要全部替换，就把 expect 写成 $hits 再调一次；只想改其中几处，改用 rep 指定行号。命中行号：$sample")
                        }
                    }
                    if (op.expect > 0 && hits != op.expect) {
                        return ApplyResult(art, null, "第 ${idx + 1} 个操作（sub）实际命中 $hits 处，和你说的 ${op.expect} 处不符，整次没有改动；确认 find 是否够长、expect 是否写错")
                    }
                }
                else -> return ApplyResult(art, null, "第 ${idx + 1} 个操作的 op=\"${op.type}\" 不认识，只能是 del / ins / rep / sub")
            }
        }

        if (add == 0 && del == 0) return ApplyResult(art, null, "这些操作没有改动任何行")

        // 行在改完后的文档里是第几行
        val finalNo = HashMap<Cell, Int>()
        lines.forEachIndexed { i, c -> if (!finalNo.containsKey(c)) finalNo[c] = i + 1 }
        // 本次调用里被删掉/替换掉的行
        val changed = HashSet<Cell>()
        for (r in rows) if (r.kind == "-") r.cell?.let { changed.add(it) }

        val shown = ArrayList<Row>()
        val emitted = HashSet<Cell>()
        var lastLeft = 0
        for (r in rows) {
            val c = r.cell
            when (r.kind) {
                " " -> {
                    if (c == null || c in changed || c in emitted) continue
                    val p = finalNo[c] ?: continue
                    emitted.add(c)
                    val left = if (c.orig > 0) c.orig else 0
                    if (lastLeft > 0 && left > 0 && left - lastLeft > 1) shown.add(Row("…", -1, ""))
                    shown.add(Row(" ", left, r.text, p))
                    if (left > 0) lastLeft = left
                }
                "-" -> {
                    val left = r.no
                    if (lastLeft > 0 && left > 0 && left - lastLeft > 1) shown.add(Row("…", -1, ""))
                    shown.add(Row("-", left, r.text, 0))
                    if (left > 0) lastLeft = left
                }
                else -> {
                    if (c != null) {
                        if (c in emitted) continue
                        val p = finalNo[c] ?: continue // 插进去又被删了，不画
                        emitted.add(c)
                        shown.add(Row("+", 0, r.text, p))
                    } else {
                        shown.add(Row("+", 0, r.text, 0))
                    }
                }
            }
        }

        val edit = recordEdit(art, shown, add, del)
        art.content = joinLines(lines.map { it.text })
        art.updated = System.currentTimeMillis()
        saveArtifacts()
        return ApplyResult(art, edit, null)
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val art = items.firstOrNull { it.id == id } ?: return false
        items.remove(art)
        editList.removeAll { it.artId == id }
        deleteBody(id)
        deleteEditFiles(id)
        saveArtifacts()
        saveEdits()
        return true
    }

    @Synchronized
    fun rename(id: String, name: String): Boolean {
        val art = items.firstOrNull { it.id == id } ?: return false
        art.name = name.trim().ifBlank { art.name }
        art.updated = System.currentTimeMillis()
        saveArtifacts()
        return true
    }

    // 自动收集已去掉：以前回答里出现的代码块会被自动收成产物，讲解里的片段全进了列表，
    // 反而把真正的文件刷得找不着。现在只有模型主动 artifact_save 和用户附件同步两种来源。

    // ---- 内部 ----

    private fun recordEdit(art: Artifact, rows: List<Row>, add: Int, del: Int): Edit {
        // 不再按 400 行截断：几千行的代码改一次，diff 也该是完整的。
        // 防膨胀交给 trimEdits 的总量预算，而不是砍单条记录；展示行与旧全文都落独立文件。
        val before = art.content
        val edit = Edit(
            id = newId(), artId = art.id, name = art.name, ts = System.currentTimeMillis(),
            add = add, del = del, rowCount = rows.size, beforeChars = before.length,
            undoable = true, undone = false
        )
        edit.rowsCache = rows
        edit.beforeCache = before
        appendDiff(edit, rows)
        val bytes = before.toByteArray(Charsets.UTF_8)
        edit.off = appendBefore(art.id, before)
        edit.len = bytes.size
        if (edit.off < 0) {
            edit.beforeChars = 0
            edit.undoable = false
        }
        editList.add(edit)
        trimEdits()
        saveEdits()
        return edit
    }

    /** 三重预算：条数、总行数、旧全文总量。先丢最旧的旧全文（失去回退能力但还能看 diff），再丢最旧的整条记录。 */
    private fun trimEdits() {
        // 1) 旧全文超预算：从最旧的开始清掉旧全文（失去回退能力但还能看 diff），最后把旧全文池重写一遍
        var beforeTotal = editList.sumOf { it.beforeChars.toLong() }
        val dirty = HashSet<String>()
        for (e in editList) {
            if (beforeTotal <= MAX_TOTAL_BEFORE) break
            if (e.beforeChars == 0) continue
            beforeTotal -= e.beforeChars
            e.beforeChars = 0
            e.beforeCache = ""
            e.off = -1L
            e.len = 0
            e.undoable = false
            dirty.add(e.artId)
        }
        dirty.forEach { compactUndo(it) }
        // 2) 条数 / 总行数超预算：从最旧的整条淘汰（聊天里旧行点开会提示「记录已清理」）
        var dropped = false
        while (editList.size > MAX_EDITS) {
            editList.removeAt(0)
            dropped = true
        }
        var rowsTotal = editList.sumOf { it.rowCount }
        while (editList.size > 1 && rowsTotal > MAX_TOTAL_ROWS) {
            val old = editList.removeAt(0)
            rowsTotal -= old.rowCount
            dropped = true
        }
        // 整条淘汰后重写受影响的改动日志/旧全文池，别留孤儿字节
        if (dropped) {
            val liveArts = editList.map { it.artId }.toSet()
            items.forEach { a -> if (a.id !in liveArts) deleteEditFiles(a.id) }
            liveArts.forEach { rewriteLog(it) }
        }
    }

    /** 按现存记录重写某产物的改动日志（只有淘汰记录时才做一次）。 */
    private fun rewriteLog(artId: String) {
        runCatching {
            val list = editList.filter { it.artId == artId }
            val f = logFile(artId) ?: return
            if (list.isEmpty()) {
                if (f.exists()) f.delete()
                deleteEditFiles(artId)
                return
            }
            f.delete()
            list.forEach { e ->
                val rows = rowsOf(e)
                appendDiff(e, rows)
            }
        }
    }

    /**
     * 回退到这次改动之前：正文恢复成该记录的 before，并记一条新的改动（红=现在的行、绿=回退后的行）。
     * 回退本身也能再回退（新的那条记录带 before），但同一条不能连着回退两次。
     */
    @Synchronized
    fun undo(editId: String): ApplyResult {
        val e = editList.firstOrNull { it.id == editId }
            ?: return ApplyResult(null, null, "改动记录已清理（只保留最近的改动），这条回退不了")
        val art = get(e.artId) ?: return ApplyResult(null, null, "产物已被删除，回退不了")
        if (e.undone) return ApplyResult(art, null, "这次改动已经回退过了")
        if (!e.undoable || e.beforeChars == 0) {
            return ApplyResult(art, null, "这次改动没保留旧全文（记录太旧），回退不了")
        }
        val beforeText = beforeOf(e)
        if (beforeText.isEmpty()) return ApplyResult(art, null, "这次改动的旧全文文件已清理，回退不了")
        val cur = splitLines(art.content)
        val tgt = splitLines(beforeText)
        // 前后缀裁掉相同的行，只把真正变化的区间画出来，几千行的文件回退一条小改动也不会画满整篇
        var prefix = 0
        while (prefix < cur.size && prefix < tgt.size && cur[prefix] == tgt[prefix]) prefix++
        var suffix = 0
        while (suffix < cur.size - prefix && suffix < tgt.size - prefix &&
            cur[cur.size - 1 - suffix] == tgt[tgt.size - 1 - suffix]
        ) suffix++
        val rows = ArrayList<Row>()
        val lastCur = cur.size - suffix
        val lastTgt = tgt.size - suffix
        if (prefix > 0) rows.add(Row(" ", prefix, cur[prefix - 1], prefix))
        for (i in prefix until lastCur) rows.add(Row("-", i + 1, cur[i], 0))
        for (i in prefix until lastTgt) rows.add(Row("+", 0, tgt[i], i + 1))
        if (suffix > 0) rows.add(Row(" ", lastCur + 1, cur[lastCur], lastTgt + 1))
        val add = tgt.size - suffix - prefix
        val del = cur.size - suffix - prefix
        val ne = recordEdit(art, rows, add, del)
        e.undone = true
        art.content = beforeText
        art.updated = System.currentTimeMillis()
        saveArtifacts()
        saveEdits()
        return ApplyResult(art, ne, null)
    }

    private fun trimArtifacts() {
        if (items.size <= maxArtifacts()) return
        fun drop(a: Artifact) {
            items.remove(a)
            deleteBody(a.id)
            editList.removeAll { it.artId == a.id }
            deleteEditFiles(a.id)
        }
        // 先删别的会话里最旧的自动收集产物，尽量不动当前正在聊的这个会话；不够再按最旧删
        val other = items.filter { it.src == "auto" && it.conv != currentConv }.sortedBy { it.updated }
        for (a in other) {
            if (items.size <= maxArtifacts()) break
            drop(a)
        }
        val removable = items.filter { it.src == "auto" }.sortedBy { it.updated }
        for (a in removable) {
            if (items.size <= maxArtifacts()) break
            drop(a)
        }
        while (items.size > maxArtifacts()) {
            val victim = items.minByOrNull { it.updated } ?: break
            drop(victim)
        }
    }

    private fun cleanName(name: String, lang: String): String {
        val base = name.trim().replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), "_").ifBlank { "未命名" }
        val hasExt = base.contains('.') && base.substringAfterLast('.').length in 1..8
        if (hasExt) return base.take(60)
        return "$base.${fileExt(lang, "")}".take(60)
    }

    /** 落成文件时用的扩展名：认得的语言用它自己（js/json/py…），认不出才退回 txt。 */
    private fun fileExt(lang: String, content: String): String {
        val l = lang.lowercase().trim()
        if (l.isNotEmpty()) {
            if (FILE_LANGS.contains(l)) return LANG_ALIAS[l] ?: l
            if (Regex("^[a-z0-9]{1,6}$").matches(l)) return l
        }
        return if (looksLikeHtml(content)) "html" else "txt"
    }

    private fun looksLikeHtml(content: String): Boolean {
        val head = content.trimStart()
        return head.startsWith("<!doctype", true) || head.startsWith("<html", true) || content.contains("<body", true)
    }

    private fun uniqueName(base: String, conv: String): String {
        val scope = items.filter { it.conv == conv }
        if (scope.none { it.name == base }) return base
        val stem = base.substringBeforeLast('.', base)
        val ext = base.substringAfterLast('.', "")
        var n = 2
        while (true) {
            val candidate = if (ext.isBlank()) "$stem ($n)" else "$stem ($n).$ext"
            if (scope.none { it.name == candidate }) return candidate
            n++
        }
    }

    private fun normLang(lang: String, content: String): String = fileExt(lang, content)

    private fun newId(): String {
        val chars = "abcdefghijkmnpqrstuvwxyz23456789"
        while (true) {
            val sb = StringBuilder()
            repeat(6) { sb.append(chars[(Math.random() * chars.length).toInt()]) }
            val id = sb.toString()
            if (items.none { it.id == id }) return id
        }
    }

    private fun hashOf(s: String): String {
        val md = MessageDigest.getInstance("MD5")
        return md.digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** 一段文本里出现几次（不重叠计数），批量替换和搜索计数都用它。 */
    fun countOf(s: String, sub: String): Int {
        if (sub.isEmpty()) return 0
        var i = 0
        var n = 0
        while (true) {
            val p = s.indexOf(sub, i)
            if (p < 0) break
            n++
            i = p + sub.length
        }
        return n
    }

    private fun splitLines(s: String): List<String> = if (s.isEmpty()) listOf("") else s.split("\n")

    private fun joinLines(lines: List<String>): String = lines.joinToString("\n")

    private fun lineCount(s: String): Int = if (s.isEmpty()) 0 else s.count { it == '\n' } + 1

    /**
     * 在产物里搜字符串，返回命中的行号和那一行内容（最多 [limit] 条）。
     * 十万行的文件不必整篇读进模型上下文：搜一下拿到行号，再 artifact_read 读附近几十行就够了。
     */
    @Synchronized
    fun search(id: String, query: String, limit: Int = 100, regex: Boolean = false): List<Pair<Int, String>> {
        val art = get(id) ?: return emptyList()
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val pattern = if (regex) {
            runCatching { Regex(q, RegexOption.IGNORE_CASE) }.getOrNull() ?: return emptyList()
        } else null
        val out = ArrayList<Pair<Int, String>>()
        val lines = splitLines(art.content)
        for (i in lines.indices) {
            val line = lines[i]
            val hit = if (pattern != null) pattern.containsMatchIn(line) else line.contains(q, ignoreCase = true)
            if (hit) {
                out.add((i + 1) to line.trim().take(300))
                if (out.size >= limit) break
            }
        }
        return out
    }

    /** 供界面画行号用。 */
    fun linesOf(s: String): List<String> = splitLines(s)
}
