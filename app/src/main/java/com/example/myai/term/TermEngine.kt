package com.example.myai.term

import android.content.Context
import android.net.Uri
import android.os.Build
import com.example.myai.adb.AdbManager
import com.example.myai.data.Attachment
import com.example.myai.net.ChatApi
import com.example.myai.util.AttachmentParser
import com.example.myai.util.DocRenderLog
import com.example.myai.util.DocRenderer
import com.example.myai.util.DocHtml
import com.example.myai.util.PptHtml
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** 终端身份档位。 */
enum class Perm(val label: String) { NOROOT("App"), ADB("ADB"), ROOT("ROOT") }

/** 记录区的一行：kind 决定颜色，file/dir 行可点开菜单（不用手打路径）。 */
data class Line(val text: String, val kind: String = OUT, val path: String = "", val isDir: Boolean = false) {
    companion object {
        const val OUT = "out"
        const val CMD = "cmd"
        const val ERR = "err"
        const val TIP = "tip"
        const val FILE = "file"
        const val DIR = "dir"
        const val STREAM = "stream"
    }
}

/** 引擎交回界面执行的动作（编辑器、送模型、预览、切档、删除确认都要 UI 参与）。 */
sealed class Act {
    data class Edit(val path: String, val content: String) : Act()
    data class Send(val path: String, val content: String) : Act()
    data class Preview(val path: String, val html: String) : Act()
    data class AskDelete(val path: String, val recursive: Boolean) : Act()
    data class SwitchPerm(val perm: Perm) : Act()
    object Clear : Act()
    object RequestStorage : Act()
}

/**
 * 「假终端」命令引擎：命令由软件实现、输出自己排版，不申请真终端设备，
 * 因此 vi / send / open 能直接跳原生界面。三条后端按档位切换：App 文件 API / ADB shell / su。
 */
class TermEngine(private val ctx: Context) {

    var perm: Perm = Perm.NOROOT
    var cwd: String = "/storage/emulated/0"
    private val external = "/storage/emulated/0"

    data class Entry(val name: String, val size: Long, val isDir: Boolean, val mtime: String = "")

    /** 执行一行命令 → 显示内容 + 待办动作。必须在后台线程调用。live 用于 HTTP 边收边显示。 */
    fun run(rawLine: String, live: Live? = null): Pair<List<Line>, List<Act>> {
        val out = ArrayList<Line>()
        val acts = ArrayList<Act>()
        val line = rawLine.trim()
        if (line.isEmpty()) return out to acts

        if (line.startsWith("//") && !line.contains(" ")) {
            when (line.lowercase()) {
                "//noroot", "//app" -> acts.add(Act.SwitchPerm(Perm.NOROOT))
                "//adb" -> acts.add(Act.SwitchPerm(Perm.ADB))
                "//isroot", "//root" -> acts.add(Act.SwitchPerm(Perm.ROOT))
                "//grant" -> acts.add(Act.RequestStorage)
                else -> {
                    out.add(Line("档位只有三种：//noroot（App 自己）· //adb · //isroot", Line.ERR))
                    out.add(Line("要改 /storage 下的文件，先 //grant 授权，或切 //adb。", Line.TIP))
                }
            }
            return out to acts
        }

        val redirect = redirectTarget(line)
        if (redirect != null && redirect.second.isBlank()) {
            out.add(Line("重定向缺文件名：echo 内容 > 文件", Line.ERR))
            return out to acts
        }
        val tokens = tokenize(line.substring(0, redirect?.third ?: line.length).trim())
        if (tokens.isEmpty()) return out to acts
        val name = tokens[0].lowercase()
        val args = tokens.drop(1)

        if (redirect != null && name != "echo" && name != "printf" && name !in SHELLABLE)
            out.add(Line("这条命令不支持 > 重定向（> 只配 echo … > 文件，或交给通道执行的命令）", Line.TIP))

        when (name) {
            "help", "?", "？", "帮助" -> out.addAll(help())
            "clear", "cls" -> acts.add(Act.Clear)
            "pwd" -> out.add(Line(cwd))
            "cd" -> out.add(cd(args.firstOrNull() ?: external))
            "ls", "dir" -> out.addAll(ls(args))
            "cat", "more", "type" -> out.addAll(cat(args))
            "head" -> out.addAll(headTail(args, false))
            "tail" -> out.addAll(headTail(args, true))
            "find" -> out.addAll(find(args))
            "grep" -> out.addAll(grep(args))
            "stat" -> out.addAll(statOne(args))
            "df" -> out.addAll(df())
            "whoami", "id" -> out.add(Line(execShell("id 2>&1").trim()))
            "touch", "mkdir" -> out.add(makeOne(name, args))
            "rm", "del", "erase" -> delete(args, true, out, acts)
            "rmdir" -> delete(args, false, out, acts)
            "mv", "ren", "rename" -> out.add(move(args, false))
            "cp" -> out.add(move(args, true))
            "echo", "printf" -> {
                val text = args.joinToString(" ").trim('"')
                if (redirect != null) out.add(writeText(redirect.second, text + "\n", redirect.first)) else out.add(Line(text))
            }
            "vi", "vim", "nano", "edit", "notepad" -> out.addAll(openForEdit(args, acts))
            "send", "attach" -> out.addAll(sendToModel(args, acts))
            "open", "preview" -> out.addAll(preview(args, acts))
            "log", "logcat" -> out.addAll(logcat(args))
            "post", "curl", "http" -> out.addAll(httpCall(args, live))
            "ask", "chat" -> out.addAll(ask(args, live))
            "render", "toimg" -> out.addAll(renderDoc(args, live))
            "cloudflared" -> out.addAll(runBundled(name, BUNDLED_BINS[name] ?: "", args, live))
            else -> out.add(Line(execShell(line).trim()))
        }
        return out to acts
    }

    /** 清单外的命令原样交给当前身份；只有这些允许带重定向/管道（由 sh 解释）。 */
    private val SHELLABLE = setOf(
        "dumpsys", "pm", "wm", "am", "settings", "getprop", "setprop", "input", "screencap",
        "screenrecord", "monkey", "svc", "cmd", "service", "ime", "appops", "su", "sh", "cat", "ls"
    )

    /** 随 APK 打包的可执行文件：终端命令名 → jniLibs 里的文件名 */
    private val BUNDLED_BINS = mapOf("cloudflared" to "libcloudflared.so")

    /** 长跑命令（隧道）最多挂多久，到点自动收尾，免得一条命令把终端线程占死。 */
    private val BUNDLED_MAX_MS = 10 * 60 * 1000L

    /**
     * 跑随包可执行文件（现在只有 cloudflared）。
     *
     * 为什么要专门映射命令名：Android 10 以后只有 nativeLibraryDir 里的文件允许 exec，
     * 放在私有目录的副本执行会被 SELinux 拦掉，所以不能靠 PATH，直接拿真实路径启动。
     * 输出走 [live] 逐行推到界面（隧道要边连边看），用户点「停止」才收尾。
     */
    private fun runBundled(cmdName: String, soName: String, args: List<String>, live: Live?): List<Line> {
        val out = ArrayList<Line>()
        if (soName.isEmpty()) return listOf(Line("这个随包命令没登记：$cmdName", Line.ERR))
        val bin = File(ctx.applicationInfo.nativeLibraryDir, soName)
        if (!bin.isFile) return listOf(Line("随包程序缺失：$soName（大概是当前 ABI 没打进 APK）", Line.ERR))

        val pb = ProcessBuilder(listOf(bin.absolutePath) + args)
        pb.directory(ctx.filesDir)
        pb.redirectErrorStream(true)
        // 子进程别继承 App 的 stdin（那是个 socketpair，有些程序会卡在读它上）
        pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        // cloudflared 读 ~/.cloudflared 的配置 + 伪 resolv.conf + 系统 CA；这三样缺一样就连不上
        for ((k, v) in com.example.myai.net.Cloudflared.baseEnv(ctx)) pb.environment()[k] = v

        val p = try {
            pb.start()
        } catch (e: Exception) {
            return listOf(Line("启动失败：${e.message ?: e.javaClass.simpleName}", Line.ERR))
        }

        val collected = StringBuilder()
        val reader = Thread {
            runCatching {
                p.inputStream.bufferedReader().useLines { seq ->
                    for (l in seq) {
                        collected.append(l).append('\n')
                        live?.raw(l)
                    }
                }
            }
        }
        reader.isDaemon = true
        reader.start()

        val deadline = System.currentTimeMillis() + BUNDLED_MAX_MS
        while (p.isAlive) {
            if (live?.stopped() == true) {
                p.destroy()
                out.add(Line("（已停止 $cmdName）", Line.TIP))
                break
            }
            if (System.currentTimeMillis() > deadline) {
                p.destroy()
                out.add(Line("（$cmdName 跑了 10 分钟，已自动结束；要长期挂着去设置里点「开启内网穿透」）", Line.TIP))
                break
            }
            Thread.sleep(200)
        }
        runCatching { p.waitFor(2, TimeUnit.SECONDS) }
        reader.join(600)

        // 有 live 时每行已经推给界面了，这里不要再整段回一遍；只补一句退出码
        if (live == null) {
            val text = collected.toString().trimEnd()
            if (text.isNotBlank()) out.add(Line(text))
        }
        val code = runCatching { p.exitValue() }.getOrNull()
        if (code != null && code != 0 && code != 143) {
            out.add(Line("$cmdName 退出码 $code${if (live == null) "（看上面输出）" else ""}", Line.TIP))
        }
        return out
    }

    private fun help(): List<Line> = listOf(
        Line("这是 App 自己做的终端：命令由软件实现、界面自己画，所以 vi 能弹原生编辑器、send 能直接挂附件。", Line.TIP),
        Line("位置：cd 目录 · pwd · ls [目录]（点列表里的 .. 回上级）"),
        Line("看：cat 文件 · head/tail 文件 · grep 关键词 [文件] · find 名称 · stat 文件 · df"),
        Line("改：vi 文件（全屏编辑，保存即写回）· echo 内容 > 文件 · touch · mkdir · cp · mv"),
        Line("删：rm 文件 · rmdir 目录 —— 都会先弹确认"),
        Line("出口：send 文件（挂成聊天附件）· open 文件（html 直接预览）· log [行数] [标签]"),
        Line("转图片：render 文件路径 [-n 页数] [-o 输出目录] —— 本机把 docx/pptx/ppt/doc 排成一页张图片存盘，不联网；成不成看它打出的视口/页数/耗时"),
        Line("问模型：ask 你要问的话 [-f 文件路径]（-f/-i 可重复）—— 用「模型与设置」里模型1 的地址和密钥直接发 POST，一次一句不带上下文"),
        Line("  能带的文件同聊天页：txt/md/json/csv/log/代码、docx/pptx/ppt/doc（勾了视觉就本机逐页成图，没勾抽文字）、xls/xlsx、pdf（同上）、图片、视频（要勾视觉或理解视频）；zip 等不行"),
        Line("发请求：post 网址 -d '{\"a\":1}' -H 'Authorization: Bearer xxx' -X PUT -m 60（curl 同义，不带 -d 就是 GET；整份请求体从文件读用 -d @body.json）"),
        Line("  末尾 --text 只流式显示正文（自动挑出模型回的 content），--all 流式显示全部（状态码/响应头/data: 原文一行行）"),
        Line("  ask 默认 --text，post 默认 --all；实际请求的网址方法都会先打印一行 → 开头"),
        Line("身份：//noroot · //adb · //isroot · //grant（申请全盘读写）"),
        Line("内网穿透：cloudflared --version · cloudflared tunnel --url http://127.0.0.1:18080（随包自带，输出逐行实时显示，长命令点「停止」收尾）"),
        Line("清单外的命令（dumpsys / pm / getprop / input …）原样交给当前身份执行。"),
        Line("点输出里的文件名就能操作，不用手打路径。", Line.TIP)
    )

    private fun cd(target: String): Line {
        val p = abs(target)
        return when {
            !exists(p) -> Line("没有这个目录：$p${noPermHint()}", Line.ERR)
            !isDir(p) -> Line("不是目录：$p", Line.ERR)
            else -> { cwd = p; Line(p) }
        }
    }

    private fun ls(args: List<String>): List<Line> {
        val showAll = args.any { it.startsWith("-") && it.contains("a") }
        val rest = args.filter { !it.startsWith("-") }
        val target = if (rest.isEmpty()) cwd else abs(rest[0])
        val items = listDir(target, showAll) ?: return listOf(Line("读不到目录：$target${noPermHint()}", Line.ERR))
        val out = ArrayList<Line>()
        out.add(Line("位置：$target", Line.TIP))
        if (target != "/") out.add(Line("目录      ..  上级", Line.DIR, parentOf(target), true))
        if (items.isEmpty()) { out.add(Line("（空）", Line.TIP)); return out }
        items.forEach { out.add(entryLine(target, it)) }
        out.add(Line("${items.size} 项 · 点一行可操作", Line.TIP))
        return out
    }

    /** Tab 补全与「点一行」共用。 */
    fun entries(dir: String): List<Entry> = listDir(dir, false) ?: emptyList()

    private fun entryLine(dir: String, it: Entry): Line = Line(
        "%-8s %9s  %-16s %s".format(if (it.isDir) "目录" else "文件", if (it.isDir) "" else fmtSize(it.size), it.mtime, it.name) +
            if (it.isDir) "/" else "",
        if (it.isDir) Line.DIR else Line.FILE, joinPath(dir, it.name), it.isDir
    )
    private fun cat(args: List<String>): List<Line> {
        val names = args.filter { !it.startsWith("-") }
        if (names.isEmpty()) return listOf(Line("用法：cat 文件名", Line.ERR))
        val out = ArrayList<Line>()
        for (n in names) {
            val p = abs(n)
            val bytes = readBytes(p)
            when {
                bytes != null -> {
                    out.add(Line("── " + p.substringAfterLast('/'), Line.TIP))
                    if (bytes.size > 2_000_000) out.add(Line("${fmtSize(bytes.size.toLong())} 太大，只显示前 2MB", Line.TIP))
                    out.addAll(textLines(String(bytes, Charsets.UTF_8).take(2_000_000), p))
                }
                isDir(p) -> out.add(Line("是目录，用 ls：$p", Line.ERR))
                else -> out.add(Line("读不到：$p${noPermHint()}", Line.ERR))
            }
        }
        return out
    }

    private fun headTail(args: List<String>, fromEnd: Boolean): List<Line> {
        val i = args.indexOf("-n")
        val n = if (i >= 0 && args.size > i + 1) args[i + 1].toIntOrNull() ?: 10 else 10
        val name = args.firstOrNull { !it.startsWith("-") && it.toIntOrNull() == null }
            ?: return listOf(Line("用法：${if (fromEnd) "tail" else "head"} [-n 行数] 文件名", Line.ERR))
        val p = abs(name)
        val bytes = readBytes(p) ?: return listOf(Line("读不到：$p${noPermHint()}", Line.ERR))
        val all = String(bytes, Charsets.UTF_8).split("\n")
        return textLines((if (fromEnd) all.takeLast(n) else all.take(n)).joinToString("\n"), p)
    }

    private fun find(args: List<String>): List<Line> {
        val pattern = args.firstOrNull { !it.startsWith("-") }?.lowercase()
            ?: return listOf(Line("用法：find 名称片段（从当前目录往下找）", Line.ERR))
        val stack = ArrayDeque<String>()
        stack.addLast(cwd)
        val hits = ArrayList<Line>()
        var scanned = 0
        while (stack.isNotEmpty() && hits.size < 150 && scanned < 3000) {
            val cur = stack.removeFirst()
            scanned++
            for (it in listDir(cur, true) ?: continue) {
                if (it.isDir) { stack.addLast(joinPath(cur, it.name)); continue }
                if (it.name.lowercase().contains(pattern)) hits.add(entryLine(cur, it))
                if (hits.size >= 150) break
            }
        }
        return if (hits.isEmpty()) listOf(Line("没找到含「$pattern」的文件（翻了 $scanned 个目录）", Line.TIP)) else hits
    }

    private fun grep(args: List<String>): List<Line> {
        val rest = args.filter { !it.startsWith("-") }
        val word = rest.firstOrNull()
            ?: return listOf(Line("用法：grep 关键词 [文件]（不写文件就在当前目录的文件里找）", Line.ERR))
        if (rest.size > 1) {
            val p = abs(rest[1])
            val bytes = readBytes(p) ?: return listOf(Line("读不到：$p${noPermHint()}", Line.ERR))
            val hits = ArrayList<Line>()
            String(bytes, Charsets.UTF_8).split("\n").forEachIndexed { i, l ->
                if (l.contains(word, true) && hits.size < 80) hits.add(Line("${i + 1}: ${clip(l)}", Line.OUT, p))
            }
            return if (hits.isEmpty()) listOf(Line("「$word」在这个文件里没有", Line.TIP)) else hits
        }
        val out = ArrayList<Line>()
        for (e in entries(cwd).filter { !it.isDir && it.size in 1..4_000_000 }.take(200)) {
            val full = joinPath(cwd, e.name)
            val bytes = readBytes(full) ?: continue
            String(bytes, Charsets.UTF_8).split("\n").forEachIndexed { i, l ->
                if (l.contains(word, true) && out.size < 120)
                    out.add(Line("${e.name}:${i + 1}: ${clip(l)}", Line.OUT, full))
            }
            if (out.size >= 120) break
        }
        return if (out.isEmpty()) listOf(Line("当前目录的文件里没有「$word」", Line.TIP)) else out
    }

    private fun statOne(args: List<String>): List<Line> {
        val name = args.firstOrNull { !it.startsWith("-") } ?: return listOf(Line("用法：stat 文件名", Line.ERR))
        val p = abs(name)
        val dir = isDir(p)
        val size = if (perm == Perm.NOROOT) (if (File(p).exists()) File(p).length() else -1L)
        else execShell("stat -c %s ${q(p)} 2>&1").trim().toLongOrNull() ?: -1L
        return listOf(
            Line("路径：$p"),
            Line("类型：" + if (dir) "目录" else if (size >= 0) "文件" else "不存在 / 看不到"),
            if (size >= 0) Line("大小：" + fmtSize(size)) else Line("大小：读不到${noPermHint()}", Line.ERR)
        )
    }

    private fun df(): List<Line> {
        val rt = Runtime.getRuntime()
        return listOf(
            Line("机型：${Build.BRAND} ${Build.MODEL} · Android API ${Build.VERSION.SDK_INT}"),
            Line("App 已用内存：约 ${(rt.totalMemory() - rt.freeMemory()) / 1048576}MB / 上限 ${rt.maxMemory() / 1048576}MB"),
            Line("当前身份：" + perm.label)
        ) + textLines(execShell("df -h /storage/emulated 2>&1"), "")
    }

    private fun makeOne(name: String, args: List<String>): Line {
        val rest = args.filter { !it.startsWith("-") }
        if (rest.isEmpty()) return Line("用法：$name 名称", Line.ERR)
        val p = abs(rest[0])
        val err = if (name == "mkdir") mkdir(p) else touch(p)
        return if (err == null) Line("已创建：$p") else Line(err, Line.ERR)
    }

    private fun move(args: List<String>, copy: Boolean): Line {
        val rest = args.filter { !it.startsWith("-") }
        if (rest.size < 2) return Line("用法：${if (copy) "cp" else "mv"} 源 目标", Line.ERR)
        val from = abs(rest[0]); val to = abs(rest[1])
        val err = if (copy) copyFile(from, to) else rename(from, to)
        return if (err == null) Line((if (copy) "已复制 " else "已移动 ") + from + " → " + to) else Line(err, Line.ERR)
    }

    private fun delete(args: List<String>, recursive: Boolean, out: MutableList<Line>, acts: MutableList<Act>) {
        val rest = args.filter { !it.startsWith("-") }
        if (rest.isEmpty()) { out.add(Line("用法：${if (recursive) "rm 文件" else "rmdir 目录"}", Line.ERR)); return }
        val p = abs(rest[0])
        if (!exists(p)) { out.add(Line("不存在：$p", Line.ERR)); return }
        acts.add(Act.AskDelete(p, recursive || isDir(p)))
    }

    private fun openForEdit(args: List<String>, acts: MutableList<Act>): List<Line> {
        val name = args.firstOrNull { !it.startsWith("-") } ?: return listOf(Line("用法：vi 文件名（弹全屏编辑器，保存写回）", Line.ERR))
        val p = abs(name)
        if (isDir(p)) return listOf(Line("$p 是目录，用 ls 看", Line.ERR))
        val bytes = readBytes(p)
        if (bytes == null) {
            if (exists(p)) return listOf(Line("读不到：$p${noPermHint()}", Line.ERR))
            acts.add(Act.Edit(p, ""))
            return listOf(Line("新建文件：$p", Line.TIP))
        }
        if (bytes.size > 4_000_000) return listOf(Line("${fmtSize(bytes.size.toLong())} 太大，编辑器不接", Line.ERR))
        acts.add(Act.Edit(p, String(bytes, Charsets.UTF_8)))
        return emptyList()
    }

    private fun sendToModel(args: List<String>, acts: MutableList<Act>): List<Line> {
        val name = args.firstOrNull { !it.startsWith("-") } ?: return listOf(Line("用法：send 文件名", Line.ERR))
        val p = abs(name)
        val bytes = readBytes(p) ?: return listOf(Line("读不到：$p${noPermHint()}", Line.ERR))
        if (bytes.size > 800_000) return listOf(Line("${fmtSize(bytes.size.toLong())} 太大，先裁一刀再发", Line.ERR))
        acts.add(Act.Send(p, String(bytes, Charsets.UTF_8)))
        return emptyList()
    }

    private fun preview(args: List<String>, acts: MutableList<Act>): List<Line> {
        val name = args.firstOrNull { !it.startsWith("-") } ?: return listOf(Line("用法：open 文件名（html 直接预览）", Line.ERR))
        val p = abs(name)
        val bytes = readBytes(p) ?: return listOf(Line("读不到：$p${noPermHint()}", Line.ERR))
        val text = String(bytes, Charsets.UTF_8)
        val head = text.trimStart().lowercase()
        if (!head.startsWith("<!doctype html") && !head.startsWith("<html")) return listOf(Line("只有 HTML 文件能预览", Line.ERR))
        acts.add(Act.Preview(p, text))
        return emptyList()
    }

    private fun logcat(args: List<String>): List<Line> {
        val n = args.firstOrNull { it.all { c -> c.isDigit() } }?.toIntOrNull() ?: 150
        val tag = args.firstOrNull { !it.all { c -> c.isDigit() } && !it.startsWith("-") }
        return textLines(execShell("logcat -d -t $n ${if (tag == null) "" else "-s $tag"} 2>&1"), "")
    }

    /**
     * 通用 HTTP：`post 网址 -d '内容' -H '头: 值' -X PUT -m 60 [--all|--text]`。
     * 默认 --all（原样看状态行/响应头/响应体），因为手调接口的人要的就是原始输出。
     */
    private fun httpCall(args: List<String>, live: Live?): List<Line> {
        var method = ""
        var body: String? = null
        var url = ""
        var mode = "all"
        var timeout = 60
        val headers = ArrayList<Pair<String, String>>()
        var bodyFrom = ""
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "-X" || a == "--method" -> { method = argAt(args, i)?.uppercase().orEmpty(); i++ }
                a == "-d" || a == "--data" -> {
                    val v = argAt(args, i)
                        ?: return listOf(Line("-d 后面要跟内容，或 @文件路径（整份请求体从文件读）", Line.ERR))
                    if (v.startsWith("@")) {
                        val p = abs(v.drop(1))
                        val data = readBytes(p) ?: return listOf(Line("读不到 body 文件：$p${noPermHint()}", Line.ERR))
                        body = String(data, Charsets.UTF_8)
                        bodyFrom = p
                    } else body = v
                    i++
                }
                a == "-H" || a == "--header" -> {
                    val h = argAt(args, i)
                    if (h != null && h.contains(':')) headers.add(h.substringBefore(':').trim() to h.substringAfter(':').trim())
                    else return listOf(Line("-H 要写成 '名字: 值'", Line.ERR))
                    i++
                }
                a == "-m" || a == "--max-time" -> { timeout = argAt(args, i)?.toIntOrNull() ?: 60; i++ }
                a == "--all" -> mode = "all"
                a == "--text" -> mode = "text"
                a.startsWith("-") -> return listOf(Line("不认得参数 $a（-H 头 · -d 内容或@文件 · -X 方法 · -m 秒 · --all/--text）", Line.ERR))
                url.isEmpty() -> url = a
                else -> return listOf(Line("多出来一个参数「$a」：网址只能有一个，内容请用 -d 给", Line.ERR))
            }
            i++
        }
        if (url.isBlank()) return listOf(Line("用法：post 网址 -d '{…}' 或 -d body.json -H 'Authorization: Bearer …'", Line.ERR))
        val target = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://" + url
        val verb = method.ifEmpty { if (body != null) "POST" else "GET" }
        val out = ArrayList<Line>()
        out.add(Line("→ $verb $target" + if (body != null) " · 内容 ${body!!.length} 字" +
            (if (bodyFrom.isNotEmpty()) "（来自 $bodyFrom）" else "") else "", Line.TIP))
        out.addAll(HttpTerm.exec(verb, target, headers, body, timeout.coerceIn(5, 300), mode, live))
        return out
    }

    private fun argAt(args: List<String>, i: Int): String? = args.getOrNull(i + 1)

    /**
     * ask：一句一个请求、不带上下文。`-f 路径`（`-i` 同义）可重复，附件复用聊天页那条管线
     * （AttachmentParser 解析 + ChatApi.buildUserContent 组 body），所以 txt/pdf/docx/图片/视频两边行为一致。
     */
    private fun ask(args: List<String>, live: Live?): List<Line> {
        var mode = "text"
        val files = ArrayList<String>()
        val words = ArrayList<String>()
        var i = 0
        while (i < args.size) {
            when (val a = args[i]) {
                "--all", "--text" -> mode = a.removePrefix("--")
                "-i", "-f", "--img", "--image", "--file" -> {
                    val next = args.getOrNull(i + 1)
                        ?: return listOf(Line("-f 后面要跟文件路径，例如 ask -f Download/报告.pdf 讲了什么", Line.ERR))
                    files.add(next); i++
                }
                else -> when {
                    a.startsWith("--file=") || a.startsWith("--img=") || a.startsWith("--image=") -> files.add(a.substringAfter("="))
                    else -> words.add(a)
                }
            }
            i++
        }
        val q = words.joinToString(" ").trim().trim('\'', '"')
        if (q.isEmpty() && files.isEmpty())
            return listOf(Line("用法：ask 你要问的话 [-f 文件路径]（末尾加 --all 看完整原始输出）", Line.ERR))
        val m = primaryModel()
            ?: return listOf(Line("还没配模型：先去「模型与设置」加一个，或用 post 自己写完整地址", Line.ERR))
        if (m.baseUrl.isBlank() || m.modelId.isBlank())
            return listOf(Line("模型「${m.label()}」的地址或 ID 是空的，补一下再问", Line.ERR))
        val url = chatEndpoint(m.baseUrl)
        val out = ArrayList<Line>()
        val spoken = if (q.isEmpty()) "请看看这些文件，说说要点。" else q
        val userMsg = org.json.JSONObject().put("role", "user")
        if (files.isEmpty()) {
            userMsg.put("content", spoken)
            out.add(Line("→ POST $url · 模型 ${m.label()} · 「${spoken.take(40)}」", Line.TIP))
        } else {
            if (!m.supportVision && !m.videoUnderstanding)
                out.add(Line("模型「${m.label()}」没勾「支持视觉／理解视频」：图片会改走本机 OCR 取文字，视频带不了。", Line.TIP))
            val atts = ArrayList<Attachment>()
            val body = StringBuilder(spoken)
            var pics = 0
            var b64Chars = 0L
            var inlineChars = 0
            for (raw in files) {
                val p = abs(raw)
                if (isDir(p)) {
                    out.add(Line("这是目录，带不了：$p", Line.ERR))
                    return out
                }
                if (!exists(p)) {
                    out.add(Line("找不到文件：$p${noPermHint()}", Line.ERR))
                    return out
                }
                val (uri, tmp) = uriFor(p)
                if (uri == null) {
                    tmp?.let { File(it).delete() }
                    out.add(Line("这份文件读不到：$p${noPermHint()}", Line.ERR))
                    return out
                }
                val r = AttachmentParser.parse(
                    ctx, uri, m.supportVision, m.videoUnderstanding, m.reasoningStyle, m.audioInput
                )
                tmp?.let { File(it).delete() }
                val a = r.attachment
                if (a == null) {
                    out.add(Line(r.warning ?: "这份文件解析不出内容：$p", Line.ERR))
                    out.add(Line("有一件附件没解析成功，整条 ask 就不发了——免得模型只看到一半。", Line.TIP))
                    return out
                }
                r.warning?.let { out.add(Line(it, Line.TIP)) }
                val imgs = a.requestImages()
                pics += imgs.size
                b64Chars += imgs.sumOf { it.base64?.length ?: 0 }
                when {
                    a.mediaType?.startsWith("video/") == true -> {
                        body.append("\n[视频: ${a.fileName}]")
                        a.extractedText?.let { body.append("\n").append(it) }
                    }
                    a.isImage -> body.append("\n[图片: ${a.fileName}]")
                    a.isAudio -> body.append("\n[音频: ${a.fileName}，随请求一起发给能听音频的模型]")
                    imgs.isNotEmpty() -> body.append("\n[分页图片: ${a.fileName}，共 ${imgs.size} 页]")
                    else -> {
                        val full = a.extractedText.orEmpty()
                        val shown = if (full.length > MAX_INLINE_CHARS)
                            full.take(MAX_INLINE_CHARS) + "\n（正文太长，终端里只截前 $MAX_INLINE_CHARS 字，要全量请压缩文件或走聊天页）"
                        else full
                        inlineChars += shown.length
                        body.append("\n【文件：${a.fileName}】\n").append(shown).append("\n【文件结束】")
                    }
                }
                val tags = ArrayList<String>()
                tags.add(fmtSize(a.size))
                if (imgs.isNotEmpty()) tags.add("内嵌 ${imgs.size} 张图")
                if (imgs.isEmpty() && a.extractedText != null) tags.add("正文 ${a.extractedText!!.length} 字")
                out.add(Line("  附件：${a.fileName} · ${tags.joinToString(" · ")}", Line.TIP))
                atts.add(a)
            }
            if (b64Chars > B64_WIRE_LIMIT) {
                out.add(Line("${atts.size} 个附件要内嵌 $pics 张图，base64 合计 ${(b64Chars / 1024 / 1024).toInt()}MB，超过 10MB——少带几张或先压缩", Line.ERR))
                return out
            }
            val msg = com.example.myai.data.SessionMessage(
                role = com.example.myai.data.MsgRole.User,
                text = body.toString(),
                attachments = atts
            )
            userMsg.put("content", ChatApi.buildUserContent(msg, true, m.reasoningStyle))
            out.add(Line("→ POST $url · 模型 ${m.label()} · ${atts.size} 个附件 · 内嵌图 $pics 张 · 正文 $inlineChars 字 · 「${spoken.take(30)}」", Line.TIP))
        }
        val payload = org.json.JSONObject()
            .put("model", m.modelId)
            .put("stream", true)
            .put("messages", org.json.JSONArray().put(userMsg))
        if (m.temperature > 0.0) payload.put("temperature", m.temperature)
        if (m.outputLimit > 0) payload.put("max_tokens", m.outputLimit)
        if (m.reasoningEffort.isNotBlank()) payload.put("reasoning_effort", m.reasoningEffort)
        val headers = ArrayList<Pair<String, String>>()
        if (m.apiKey.isNotBlank()) headers.add("Authorization" to "Bearer " + m.apiKey.trim())
        out.addAll(HttpTerm.exec("POST", url, headers, payload.toString(), 180, mode, live))
        return out
    }

    /**
     * 本机把 docx/pptx/ppt 排成一页张图片存盘。这条命令是整条渲染链路唯一能在真机上自证的东西：
     * 它把视口尺寸、页数、每页耗时、字节数和失败原因都打出来，不用联网、不用先配模型。
     */
    private fun renderDoc(args: List<String>, live: Live?): List<Line> {
        val out = ArrayList<Line>()
        if (live == null) {
            out.add(Line("这条命令要边跑边看，请在终端界面里运行。", Line.ERR))
            return out
        }
        val usage = Line("用法：render 文件路径 [-n 页数] [-o 输出目录]", Line.TIP)
        var path = ""
        var maxPages = 30
        var dir = "$external/Download/myai/docimg"
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "-n" || a == "--pages" -> {
                    maxPages = args.getOrNull(i + 1)?.toIntOrNull() ?: 0
                    if (maxPages < 1 || maxPages > 40) {
                        out.add(Line("-n 要写 1 到 40 之间的数字", Line.ERR))
                        return out
                    }
                    i += 2
                }
                a == "-o" || a == "--out" -> {
                    dir = abs(args.getOrNull(i + 1) ?: "")
                    if (dir.isEmpty()) { out.add(Line("-o 后面要接目录", Line.ERR)); return out }
                    i += 2
                }
                a.startsWith("-") -> { out.add(Line("不认的参数：$a", Line.ERR)); out.add(usage); return out }
                else -> {
                    if (path.isNotEmpty()) { out.add(Line("一次只转一个文件", Line.ERR)); return out }
                    path = abs(a)
                    i++
                }
            }
        }
        if (path.isEmpty()) { out.add(Line("要先给一个文件路径", Line.ERR)); out.add(usage); return out }
        val ext = path.substringAfterLast('.', "").lowercase()
        if (ext != "docx" && ext != "pptx" && ext != "ppt" && ext != "doc") {
            out.add(Line("只能转 docx / pptx / ppt / doc：.$ext 不行。", Line.ERR))
            out.add(Line("pdf 本来就能逐页出图，直接用 ask -f（.xls 也能用 ask -f 读表格文字）。", Line.TIP))
            return out
        }
        if (isDir(path)) { out.add(Line("这是目录，带不了：$path", Line.ERR)); return out }
        val bytes = readBytes(path)
        if (bytes == null) { out.add(Line("读不到文件：$path${noPermHint()}", Line.ERR)); return out }
        if (bytes.size < 44) { out.add(Line("文件只有 ${bytes.size} 字节，不像 docx/pptx/ppt", Line.ERR)); return out }

        val hold = File(ctx.cacheDir, "term_render").apply { mkdirs() }
        val src = File(hold, System.currentTimeMillis().toString(36) + "." + ext)
        src.writeBytes(bytes)
        val base = path.substringAfterLast('/').substringBeforeLast('.')
        out.add(Line("→ 本机渲染 $base.$ext · ${bytes.size / 1024}KB · 最多 $maxPages 页", Line.TIP))
        val t0 = System.currentTimeMillis()
        val dlog = DocRenderLog()
        dlog.onStage = { s -> live.raw("  " + s) }
        if (ext == "ppt") PptHtml.render(ctx, bytes, maxPages, 200_000L, dlog)
        else if (ext == "doc") DocHtml.render(ctx, bytes, maxPages, 200_000L, dlog)
        else DocRenderer.render(ctx, Uri.fromFile(src), ext, maxPages, if (ext == "docx") 200_000L else 150_000L, dlog)
        val ms = System.currentTimeMillis() - t0
        dlog.logs.takeLast(24).forEach { live.raw("· $it") }
        src.delete()
        if (dlog.pages.isEmpty()) {
            out.add(Line("一张图都没出：${dlog.fatal ?: "渲染没报错，但没交回图片"}（耗了 ${ms / 1000} 秒）", Line.ERR))
            dlog.pageErrs.take(5).forEach { out.add(Line("  $it", Line.ERR)) }
            return out
        }
        val dirFile = File(dir)
        if (!dirFile.isDirectory && !dirFile.mkdirs()) {
            out.add(Line("建不出输出目录：$dir", Line.ERR))
            out.add(Line("换个能写的位置，比如 -o '$external/Download/myai/docimg'；App 身份写不了就切 //adb。", Line.TIP))
            return out
        }
        var saved = 0
        var lastErr = ""
        dlog.pages.forEachIndexed { idx, jpg ->
            runCatching { File(dirFile, "$base-第${idx + 1}页.jpg").writeBytes(jpg) }
                .onSuccess { saved++ }
                .onFailure { lastErr = it.message ?: it.javaClass.simpleName }
        }
        if (saved == 0) {
            out.add(Line("图渲染出来了但存不下去：$lastErr", Line.ERR))
            out.add(Line("用 -o 指个 App 能写的目录，或切 //adb 再跑。", Line.TIP))
            return out
        }
        out.add(Line(
            "出图 ${dlog.pages.size} 页，存下 $saved 张 · JPEG 共 ${dlog.totalBytes() / 1024}KB · 耗时 ${ms / 1000} 秒",
            if (saved == dlog.pages.size) Line.OUT else Line.ERR
        ))
        out.add(Line("位置：$dir/$base-第1页.jpg … 第${saved}页.jpg", Line.TIP))
        dlog.note?.let { out.add(Line("说明：$it", Line.TIP)) }
        if (dlog.pageErrs.isNotEmpty()) {
            out.add(Line("有 ${dlog.pageErrs.size} 页没出图：" + dlog.pageErrs.take(3).joinToString("；"), Line.ERR))
        }
        return out
    }

    /** App 自己读得到就直接 file://；读不到（只有 ADB/root 能碰的路径）先按当前身份拖进缓存，调用方解析完删掉。 */
    private fun uriFor(path: String): Pair<Uri?, String?> {
        val f = File(path)
        if (f.isFile && f.canRead()) return Uri.fromFile(f) to null
        val data = readBytes(path) ?: return null to null
        val dir = File(ctx.cacheDir, "term_ask").apply { mkdirs() }
        val tmp = File(dir, System.currentTimeMillis().toString(36) + "-" + path.substringAfterLast('/'))
        return if (runCatching { tmp.writeBytes(data) }.isSuccess) Uri.fromFile(tmp) to tmp.absolutePath
        else null to tmp.absolutePath
    }

    private fun primaryModel(): com.example.myai.data.ModelConfig? {
        val key = com.example.myai.data.Store.config.selectedModel1
        val brk = key.indexOf('\n')
        val name = if (brk >= 0) key.substring(0, brk) else key
        val id = if (brk >= 0) key.substring(brk + 1) else ""
        return com.example.myai.data.Store.models.firstOrNull { it.displayName == name && it.modelId == id }
            ?: com.example.myai.data.Store.models.firstOrNull()
    }

    /** 地址就是打印出来的那个：填到 v1 就补 /chat/completions，填了完整端点就原样用。 */
    private fun chatEndpoint(base: String): String {
        val b = base.trim().trimEnd('/')
        return if (b.contains("/chat/completions")) b else "$b/chat/completions"
    }

    /** 编辑器保存回写用。返回 null=成功。 */
    fun writeFileText(path: String, text: String): String? =
        writeBytes(if (path.startsWith("/")) path else abs(path), text.toByteArray(Charsets.UTF_8))

    fun writeAppendLine(path: String, text: String): String? {
        val p = if (path.startsWith("/")) path else abs(path)
        val old = readBytes(p)?.let { String(it, Charsets.UTF_8) } ?: ""
        val glue = if (old.isEmpty() || old.endsWith("\n")) "" else "\n"
        return writeBytes(p, (old + glue + text + "\n").toByteArray(Charsets.UTF_8))
    }

    // ---- 三档后端 ----

    private fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun execShell(cmd: String, timeoutMs: Long = 15_000L): String = when (perm) {
        Perm.ADB -> if (AdbManager.isConnected) AdbManager.runShell(cmd, timeoutMs)
        else "（ADB 未连接：点顶部「获取ADB」，或输 //noroot 用 App 身份）"
        Perm.ROOT -> localExec(listOf("su", "-c", cmd), timeoutMs)
        Perm.NOROOT -> localExec(listOf("/system/bin/sh", "-c", cmd), timeoutMs)
    }

    private fun localExec(argv: List<String>, timeoutMs: Long): String = try {
        val p = ProcessBuilder(argv).redirectErrorStream(true).start()
        val buf = ByteArrayOutputStream()
        val reader = Thread { runCatching { p.inputStream.use { it.copyTo(buf) } } }
        reader.isDaemon = true
        reader.start()
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            p.destroyForcibly()
            "（命令超过 ${timeoutMs / 1000}s，已中止）\n" + buf.toString("UTF-8")
        } else {
            reader.join(400)
            val text = buf.toString("UTF-8")
            if (p.exitValue() != 0 && text.isBlank()) "（命令退出码 ${p.exitValue()}，无输出）" else text
        }
    } catch (e: Exception) {
        "（执行失败：${e.message ?: e.javaClass.simpleName}）"
    }

    private fun listDir(path: String, showAll: Boolean): List<Entry>? {
        return when (perm) {
            Perm.NOROOT -> {
                val fs = File(path).listFiles() ?: return null
                fs.filter { showAll || !it.name.startsWith(".") }
                    .map { Entry(it.name, if (it.isDirectory) 0 else it.length(), it.isDirectory, fmtTime(it.lastModified())) }
                    .sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
            }
            else -> {
                val raw = execShell("ls -l${if (showAll) " -a" else ""} ${q(path)} 2>&1")
                if (looksFailed(raw)) return null
                parseLs(raw, showAll)
            }
        }
    }

    /** toybox `ls -l`：mode links owner group size date time 名字（名字可含空格，从第 8 列起）。 */
    private fun parseLs(raw: String, showAll: Boolean): List<Entry> {
        val out = ArrayList<Entry>()
        for (l in raw.split("\n")) {
            if (l.isBlank() || l.startsWith("total ")) continue
            val type = l[0]
            if (!type.isLetter() && type != '-') continue
            val f = l.trim().split(Regex("\\s+"))
            if (f.size < 8) continue
            val name = f.drop(7).joinToString(" ").substringBefore(" -> ")
            if (name == "." || name == "..") continue
            if (!showAll && name.startsWith(".")) continue
            out.add(Entry(name, f[4].toLongOrNull() ?: 0L, type == 'd' || name.endsWith("/"), f[5] + " " + f[6]))
        }
        return out.sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
    }

    private fun exists(path: String): Boolean = when (perm) {
        Perm.NOROOT -> File(path).exists()
        else -> execShell("[ -e ${q(path)} ] && echo yes || echo no").trim() == "yes"
    }

    private fun isDir(path: String): Boolean = when (perm) {
        Perm.NOROOT -> File(path).isDirectory
        else -> execShell("[ -d ${q(path)} ] && echo yes || echo no").trim() == "yes"
    }

    private fun readBytes(path: String): ByteArray? = when (perm) {
        Perm.NOROOT -> runCatching { File(path).readBytes() }.getOrNull()
        Perm.ADB -> AdbManager.execOutBytes("cat ${q(path)}")
        Perm.ROOT -> {
            val b64 = execShell("base64 ${q(path)} 2>/dev/null").trim()
            if (b64.isEmpty() || b64.startsWith("（")) null
            else runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }.getOrNull()
        }
    }

    /** null=成功，否则是给用户看的错误文字。 */
    private fun writeBytes(path: String, data: ByteArray): String? = when (perm) {
        Perm.NOROOT -> runCatching { File(path).writeBytes(data) }
            .fold(onSuccess = { null }, onFailure = { "写不了：${it.message}${noPermHint()}" })
        Perm.ADB -> if (!AdbManager.isConnected) "ADB 未连接，写不了。${noPermHint()}" else writeByBase64(path, data)
        Perm.ROOT -> writeByBase64(path, data)
    }

    /** 通道没有 stdin，就用 base64 分块拼；每块长度取 4 的倍数才能各块独立解码。 */
    private fun writeByBase64(path: String, data: ByteArray): String? {
        val open = execShell(": > ${q(path)} 2>&1", 30_000L)
        if (looksFailed(open)) return open.trim()
        val b64 = android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP)
        var i = 0
        while (i < b64.length) {
            val piece = b64.substring(i, minOf(i + 48000, b64.length))
            val r = execShell("printf %s ${q(piece)} | base64 -d >> ${q(path)} 2>&1", 30_000L)
            if (looksFailed(r)) return r.trim()
            i += 48000
        }
        return null
    }

    private fun looksFailed(text: String): Boolean {
        val t = text.trim()
        return t.isEmpty() || t.startsWith("（") || t.startsWith("ls:") ||
            t.contains("No such file") || t.contains("Permission denied") || t.contains("Read-only")
    }

    private fun mkdir(path: String): String? = when (perm) {
        Perm.NOROOT -> if (File(path).mkdirs() || File(path).isDirectory) null else "建不了：$path${noPermHint()}"
        else -> execShell("mkdir -p ${q(path)} 2>&1").trim().takeIf { looksFailed(it) }
    }

    private fun touch(path: String): String? = when (perm) {
        Perm.NOROOT -> if (File(path).exists() || writeBytes(path, ByteArray(0)) == null) null else "建不了：$path${noPermHint()}"
        else -> execShell("touch ${q(path)} 2>&1").trim().takeIf { looksFailed(it) }
    }

    private fun rename(from: String, to: String): String? = when (perm) {
        Perm.NOROOT -> if (File(from).renameTo(File(to))) null else "移动失败（App 身份跨分区改名不支持，改用 cp + rm）"
        else -> execShell("mv ${q(from)} ${q(to)} 2>&1").trim().takeIf { looksFailed(it) }
    }

    private fun copyFile(from: String, to: String): String? =
        readBytes(from)?.let { writeBytes(to, it) } ?: "读不到：$from${noPermHint()}"

    fun deletePath(path: String, recursive: Boolean): String? = when (perm) {
        Perm.NOROOT -> {
            val f = File(path)
            when {
                !f.exists() -> "不存在：$path"
                f.isDirectory && !recursive && f.list()?.isNotEmpty() == true -> "目录非空，用 rm 才连子文件一起删"
                f.deleteRecursively() -> null
                else -> "删不掉（权限不足？）：$path"
            }
        }
        else -> execShell("rm -${if (recursive) "rf" else "f"} ${q(path)} 2>&1").trim().takeIf { looksFailed(it) }
    }

    /** root 档探测：su 不存在就明说，别让用户以为切成功了。 */
    fun probeRoot(): Pair<Boolean, String> {
        val who = localExec(listOf("su", "-c", "id"), 6_000L).trim()
        return who.contains("uid=0") to who
    }

    fun adbReady(): Boolean = AdbManager.isConnected
    fun adbStatus(): String = AdbManager.statusText()
    fun currentLabel(): String = if (cwd == external) "存储根目录" else abbrev(cwd)
    fun prompt(): String = "${currentLabel()} $ "

    private fun noPermHint(): String = when {
        perm == Perm.NOROOT && Build.VERSION.SDK_INT >= 30 &&
            !android.os.Environment.isExternalStorageManager() &&
            (cwd.startsWith("/storage") || cwd.startsWith("/data")) ->
            "\n（App 身份在 Android 11+ 看不到 /storage 里的东西：输 //grant 授权全盘，或输 //adb 用 ADB 身份）"
        perm == Perm.ADB && !AdbManager.isConnected -> "\n（ADB 未连接：点顶部「获取ADB」）"
        else -> ""
    }

    private fun writeText(target: String, text: String, append: Boolean): Line {
        val p = abs(target)
        val data = text.toByteArray(Charsets.UTF_8)
        val err = if (!append) writeBytes(p, data) else writeAppendLine(p, text.trimEnd('\n'))
        return if (err == null) Line("已写入：$p（${fmtSize(data.size.toLong())}）") else Line(err, Line.ERR)
    }

    private fun joinPath(dir: String, name: String) = if (dir.endsWith("/")) dir + name else "$dir/$name"
    private fun parentOf(path: String): String = path.trimEnd('/').substringBeforeLast('/', "/").ifEmpty { "/" }
    private fun abbrev(path: String): String = when {
        path == external || path == "/sdcard" -> "存储"
        path == "/" -> "/"
        path.startsWith("$external/") -> path.drop(external.length + 1)
        else -> path
    }

    /** 界面侧（Tab 补全）也要按同一套规则算绝对路径。 */
    fun absolute(p: String): String = abs(p)

    private fun abs(p: String): String {
        var raw = p.trim()
        if (raw.isEmpty()) return cwd
        if (raw == "~" || raw == "/sdcard") raw = external
        if (raw.startsWith("~/")) raw = "$external/" + raw.drop(2)
        if (raw.startsWith("/sdcard/")) raw = external + raw.drop("/sdcard".length)
        if (!raw.startsWith("/")) raw = cwd.trimEnd('/') + "/" + raw
        val parts = ArrayList<String>()
        for (seg in raw.split("/")) when (seg) {
            "", "." -> {}
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
            else -> parts.add(seg)
        }
        return "/" + parts.joinToString("/")
    }

    /** 找引号外的 `>` / `>>`：Triple(是否追加, 目标路径, 命令切断位置)。 */
    private fun redirectTarget(line: String): Triple<Boolean, String, Int>? {
        var quote = ' '
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (quote != ' ') {
                if (c == quote) quote = ' '
                i++
                continue
            }
            if (c == '\'' || c == '"') { quote = c; i++; continue }
            if (c == '\\' && i + 1 < line.length) { i += 2; continue }
            if (c == '>') {
                val append = i + 1 < line.length && line[i + 1] == '>'
                val rest = tokenize(line.substring(if (append) i + 2 else i + 1))
                return Triple(append, rest.firstOrNull().orEmpty(), i)
            }
            i++
        }
        return null
    }

    /** 按空格切，认单/双引号与反斜杠转义。 */
    private fun tokenize(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote = ' '
        var started = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                quote != ' ' -> if (c == quote) quote = ' ' else cur.append(c)
                c == '\\' && i + 1 < s.length -> { cur.append(s[i + 1]); i++; started = true }
                c == '\'' || c == '"' -> { quote = c; started = true }
                c == ' ' || c == '\t' -> if (started) { out.add(cur.toString()); cur.setLength(0); started = false }
                else -> { cur.append(c); started = true }
            }
            i++
        }
        if (started) out.add(cur.toString())
        return out
    }

    private fun textLines(text: String, path: String): List<Line> {
        val clean = stripAnsi(text).replace("\r\n", "\n").trimEnd('\n')
        if (clean.isBlank()) return listOf(Line("（无输出）", Line.TIP))
        val all = clean.split("\n")
        val out = ArrayList<Line>()
        all.take(MAX_LINES).forEach { out.add(Line(clip(it), Line.OUT, path)) }
        if (all.size > MAX_LINES) out.add(Line("…还有 ${all.size - MAX_LINES} 行没显示，用 head/tail/grep 缩小", Line.TIP))
        return out
    }

    private fun clip(l: String): String = if (l.length > 400) l.take(400) + " …（整行截断）" else l

    /** 系统命令爱带 ANSI 色码，显示前剥掉。 */
    private fun stripAnsi(s: String): String =
        s.replace(Regex("\u001B\\[[0-9;?]*[a-zA-Z]"), "").replace("\u0000", " ")

    private fun fmtSize(n: Long): String = when {
        n >= 1073741824 -> "%.1fG".format(n / 1073741824.0)
        n >= 1048576 -> "%.1fM".format(n / 1048576.0)
        n >= 1024 -> "%dK".format(n / 1024)
        else -> "${n}B"
    }

    private fun fmtTime(ms: Long): String =
        if (ms <= 0) "" else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    companion object {
        private const val MAX_LINES = 300

        /** 文本类附件塞进正文的字数上限（终端 ask 不过聊天页的上下文裁剪，得自己收着）。 */
        private const val MAX_INLINE_CHARS = 40000

        /** 内嵌图片的 base64 串长合计上限——供应商普遍按 10MB 串长拒。 */
        private const val B64_WIRE_LIMIT = 10L * 1024 * 1024
    }
}
