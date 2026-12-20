package com.example.myai

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.myai.data.Store
import com.example.myai.databinding.ActivityTerminalBinding
import com.example.myai.databinding.ItemTermLineBinding
import com.example.myai.term.Act
import com.example.myai.term.Line
import com.example.myai.term.Live
import com.example.myai.term.Perm
import com.example.myai.term.TermEngine
import java.util.concurrent.Executors

/**
 * 「假终端」：命令由 TermEngine 自己实现、输出自己排版，因此 vi 能弹原生编辑器、
 * send 能直接挂聊天附件，不需要真终端设备（PTY）。
 */
class TerminalActivity : AppCompatActivity() {

    private lateinit var b: ActivityTerminalBinding
    private lateinit var engine: TermEngine
    private val lines = ArrayList<Line>()
    private val history = ArrayList<String>()
    private lateinit var logAdapter: LogAdapter

    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var busy = false
    @Volatile private var stopRequested = false
    private var pendingEdit: String? = null
    /** --text 流式正文并进的那一行；-1 表示当前没有在续写的行。 */
    private var streamIdx = -1

    /** HTTP 边收边显示：raw 另起一行，chunk 并进最后那行，stopped 让后台自己收尾。 */
    private val live = object : Live {
        override fun raw(text: String) {
            if (stopRequested) return
            runOnUiThread { if (!stopRequested) append(Line(text, Line.OUT)) }
        }

        override fun chunk(text: String) {
            if (stopRequested) return
            runOnUiThread { if (!stopRequested) mergeChunk(text) }
        }

        override fun stopped(): Boolean = stopRequested || isFinishing || isDestroyed
    }

    private fun mergeChunk(chunk: String) {
        if (streamIdx in 0 until lines.size) {
            lines[streamIdx] = lines[streamIdx].copy(text = lines[streamIdx].text + chunk)
            logAdapter.notifyItemChanged(streamIdx)
        } else {
            lines.add(Line(chunk, Line.STREAM))
            streamIdx = lines.size - 1
            logAdapter.notifyItemInserted(streamIdx)
        }
        b.rvLog.scrollToPosition(lines.size - 1)
    }

    private val editorLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val path = pendingEdit
        pendingEdit = null
        if (path == null) return@registerForActivityResult
        val text = r.data?.getStringExtra("text") ?: return@registerForActivityResult
        runInBackground("保存 $path") {
            val err = engine.writeFileText(path, text)
            listOf(if (err == null) Line("已保存：$path（${text.length} 字）") else Line(err, Line.ERR))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Store.init(this)
        com.example.myai.util.ThemeHelper.apply()
        b = ActivityTerminalBinding.inflate(layoutInflater)
        setContentView(b.root)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        b.toolbar.setNavigationOnClickListener { finish() }

        engine = TermEngine(this)
        logAdapter = LogAdapter()
        b.rvLog.layoutManager = LinearLayoutManager(this)
        b.rvLog.adapter = logAdapter

        // 「运行」与键盘上的发送键必须走同一条路：记历史 + 清空输入框，否则打完命令点运行文字还赖在框里。
        b.btnRun.setOnClickListener { if (busy) stop() else run() }
        b.etCmd.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) { run(); true } else false
        }
        // Tab 键做文件补全：真终端要 PTY 才有补全，这里我们自己按当前目录补。
        b.etCmd.setOnKeyListener { _, keyCode, ev ->
            if (keyCode == KeyEvent.KEYCODE_TAB && ev.action == KeyEvent.ACTION_UP) { complete(); true } else false
        }

        b.qHome.setOnClickListener { submit("cd /storage/emulated/0") }
        b.qUp.setOnClickListener { submit("cd ..") }
        b.qLs.setOnClickListener { submit("ls") }
        b.qLog.setOnClickListener { submit("log 200 MyAI") }
        b.qDl.setOnClickListener { submit("cd /storage/emulated/0/Download/myai") }
        b.qHelp.setOnClickListener { submit("help") }
        b.qHist.setOnClickListener { showHistory() }
        b.qClear.setOnClickListener { clearLog() }
        // 这两个要用户接着打字，所以只填前缀并把光标停在末尾。
        b.qAsk.setOnClickListener { fillInput("ask ") }
        b.qPost.setOnClickListener { fillInput("post ") }

        b.btnAdb.setOnClickListener { switchTo(Perm.ADB) }
        b.btnRoot.setOnClickListener { switchTo(Perm.ROOT) }

        applyTheme()
        refreshHead()
        loadHistory()
    }

    /**
     * 深浅色靠 @color 的 values-night 自动跟随；这里只补「纯黑 (AMOLED)」——
     * 该档在夜间色板里仍是 #1E1E1E 灰，需按 MainActivity 的做法硬覆盖成纯黑。
     */
    private fun applyTheme() {
        if (!com.example.myai.util.ThemeHelper.isAmoled()) return
        b.termRoot.setBackgroundColor(android.graphics.Color.BLACK)
        b.toolbar.setBackgroundColor(android.graphics.Color.BLACK)
        b.rvLog.setBackgroundColor(android.graphics.Color.BLACK)
        val nearBlack = android.graphics.Color.parseColor("#0A0A0A")
        b.llPermRow.setBackgroundColor(nearBlack)
        b.svQuick.setBackgroundColor(nearBlack)
        b.llInput.setBackgroundColor(nearBlack)
    }

    private fun run() {
        val cmd = b.etCmd.text?.toString().orEmpty()
        if (cmd.isBlank()) return
        if (history.lastOrNull() != cmd) history.add(cmd)
        while (history.size > 100) history.removeAt(0)
        saveHistory()
        b.etCmd.setText("")
        submit(cmd)
    }

    /** 历史命令跨次进入保留（界面输出按用户要求退出即清，只有这一份留盘）。 */
    private fun loadHistory() {
        history.clear()
        val raw = getSharedPreferences("term", MODE_PRIVATE).getString("cmd_history", null) ?: return
        runCatching {
            val arr = org.json.JSONArray(raw)
            for (i in 0 until arr.length()) history.add(arr.getString(i))
        }
        while (history.size > 100) history.removeAt(0)
    }

    private fun saveHistory() {
        getSharedPreferences("term", MODE_PRIVATE).edit()
            .putString("cmd_history", org.json.JSONArray(history).toString()).apply()
    }

    private fun submit(cmd: String) {
        if (cmd.isBlank()) return
        if (busy) { append(Line("上一条还在跑，先点「停止」", Line.TIP)); return }
        append(Line("${engine.prompt()} $cmd", Line.CMD))
        busy = true
        streamIdx = -1
        stopRequested = false
        b.btnRun.text = "停止"
        io.execute {
            val res = try { engine.run(cmd, live) } catch (e: Exception) {
                listOf(Line("出错了：${e.message ?: e.javaClass.simpleName}", Line.ERR)) to emptyList<Act>()
            }
            runOnUiThread {
                busy = false
                b.btnRun.text = "运行"
                if (stopRequested) { append(Line("（已忽略这条命令的输出，后台最多 30 秒自行结束）", Line.TIP)); refreshHead(); return@runOnUiThread }
                appendAll(res.first)
                res.second.forEach { handle(it) }
                refreshHead()
            }
        }
    }

    /** 只做界面侧动作的后台任务（保存、删除）共用同一条线程，顺序有保证。 */
    private fun runInBackground(label: String, block: () -> List<Line>) {
        if (busy) { append(Line("上一条还在跑", Line.TIP)); return }
        busy = true
        b.btnRun.text = "停止"
        io.execute {
            val out = try { block() } catch (e: Exception) { listOf(Line("出错了：${e.message}", Line.ERR)) }
            runOnUiThread { busy = false; b.btnRun.text = "运行"; appendAll(out); refreshHead() }
        }
    }

    private fun stop() {
        stopRequested = true
        append(Line("已请求停止：这条命令的结果不再显示", Line.TIP))
    }

    private fun handle(act: Act) {
        when (act) {
            is Act.Clear -> clearLog()
            is Act.Edit -> {
                pendingEdit = act.path
                editorLauncher.launch(
                    Intent(this, AttachmentTextEditorActivity::class.java)
                        .putExtra("mode", "edit")
                        .putExtra("title", "编辑 " + act.path.substringAfterLast('/'))
                        .putExtra("text", act.content)
                )
                append(Line("已打开编辑器，写完点右上角「保存」就会写回文件。", Line.TIP))
            }
            is Act.Send -> {
                TermHandoff.pending = TermHandoff.File(act.path.substringAfterLast('/'), act.path, act.content)
                append(Line("已挂到聊天输入框（返回聊天页能看到 📄 附件），在聊天页发送即可。", Line.TIP))
            }
            is Act.Preview -> {
                BrowserActivity.preview(this, act.html)
                append(Line("已用浏览器打开预览：" + act.path, Line.TIP))
            }
            is Act.AskDelete -> confirmDelete(act.path, act.recursive)
            is Act.SwitchPerm -> switchTo(act.perm)
            Act.RequestStorage -> askStorage()
        }
    }

    private fun switchTo(perm: Perm) {
        when (perm) {
            Perm.NOROOT -> { engine.perm = Perm.NOROOT; append(Line("已切到 App 身份：只能碰 App 自己有权限的文件。", Line.TIP)) }
            Perm.ADB -> if (engine.adbReady()) {
                engine.perm = Perm.ADB
                append(Line("已切到 ADB 身份（${engine.adbStatus()}）：命令以 shell 权限运行，/storage 全盘可读写。", Line.TIP))
            } else {
                append(Line("ADB 还没连接。点「获取ADB」按提示配对 + 连接，连上后再切。", Line.ERR))
                com.example.myai.adb.AdbPairingService.start(this)
            }
            Perm.ROOT -> runInBackground("探测 root") {
                val (ok, who) = engine.probeRoot()
                if (ok) {
                    engine.perm = Perm.ROOT
                    listOf(Line("已切到 root 身份：$who", Line.TIP))
                } else listOf(
                    Line("拿不到 root：${who.take(160)}", Line.ERR),
                    Line("这台机器没有 su（未 root）。要管系统级的事就用 //adb。", Line.TIP)
                )
            }
        }
        refreshHead()
    }

    private fun askStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            val ok = runCatching {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                )
            }.isSuccess
            append(
                if (ok) Line("已跳到「所有文件访问」授权页，打开后回来直接 ls 就能看到内容。", Line.TIP)
                else Line("这个系统没提供该授权页；改用 //adb 身份即可读写 /storage。", Line.ERR)
            )
        } else {
            runCatching {
                requestPermissions(
                    arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    77
                )
            }
            append(Line("已弹出存储权限申请，允许后重新执行刚才的命令。", Line.TIP))
        }
        append(Line("说明：授权只影响 App 身份（//noroot）；ADB 身份本来就能读写 /storage。", Line.TIP))
    }

    private fun confirmDelete(path: String, recursive: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(if (recursive) "删除目录" else "删除")
            .setMessage(path + "\n\n" + if (recursive) "连同里面的内容一起删掉，删了就找不回来。" else "删了就找不回来。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认删除") { _, _ ->
                runInBackground("删除") {
                    val err = engine.deletePath(path, recursive)
                    listOf(if (err == null) Line("已删除：$path") else Line(err, Line.ERR))
                }
            }
            .show()
    }

    /** 快捷条填前缀：把光标停在末尾并弹键盘，用户接着打字即可。 */
    private fun fillInput(prefix: String) {
        b.etCmd.setText(prefix)
        b.etCmd.setSelection(prefix.length)
        b.etCmd.requestFocus()
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.showSoftInput(b.etCmd, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    private fun showHistory() {
        val items = history.reversed().toTypedArray()
        if (items.isEmpty()) { append(Line("还没执行过命令", Line.TIP)); return }
        AlertDialog.Builder(this).setTitle("最近命令")
            .setItems(items) { _, i -> b.etCmd.setText(items[i]) ; b.etCmd.setSelection(b.etCmd.text?.length ?: 0) }
            .show()
    }

    /** 补全最后一个词：目录补成 `名/`，文件补成 `名`。 */
    private fun complete() {
        val et: EditText = b.etCmd
        val text = et.text?.toString() ?: return
        val caret = et.selectionStart.coerceAtMost(text.length)
        val head = text.substring(0, caret)
        val start = head.lastIndexOf(' ') + 1
        val frag = head.substring(start)
        val bare = frag.trimStart('\'', '"')
        if (bare.startsWith("//")) return
        val dir = if (bare.contains('/')) absOf(bare.substringBeforeLast('/')) else engine.cwd
        val prefix = if (bare.contains('/')) bare.substringAfterLast('/') else bare
        val names = engine.entries(dir).filter { it.name.startsWith(prefix) }
        if (names.isEmpty()) { append(Line("没有以「$prefix」开头的项", Line.TIP)); return }
        if (names.size > 1) {
            appendAll(names.map { Line("  " + it.name + if (it.isDir) "/" else "", Line.TIP, joinPath(dir, it.name), it.isDir) })
            append(Line("${names.size} 个候选，再打几个字缩小", Line.TIP))
            return
        }
        val hit = names[0]
        val done = (if (bare.contains('/')) bare.substringBeforeLast('/') + "/" else "") + hit.name + if (hit.isDir) "/" else " "
        val nt = text.substring(0, start) + done + text.substring(caret)
        et.setText(nt)
        et.setSelection(start + done.length)
    }

    private fun absOf(p: String): String = engine.absolute(p)

    private fun joinPath(dir: String, name: String) = if (dir.endsWith("/")) dir + name else "$dir/$name"

    /** 点一行：目录直接进，文件弹操作菜单。 */
    private fun onLineTap(l: Line, anchor: TextView) {
        if (l.isDir) { submit("cd ${shq(l.path)}"); return }
        val items = mutableListOf("查看内容", "编辑（vi）", "发给模型", "问模型（带这个文件）", "复制路径")
        if (l.path.endsWith(".html") || l.path.endsWith(".htm")) items.add(5, "浏览器预览")
        items.add("删除")
        val pm = android.widget.PopupMenu(this, anchor)
        items.forEachIndexed { i, t -> pm.menu.add(0, i, i, t) }
        pm.setOnMenuItemClickListener { mi ->
            when (items[mi.itemId]) {
                "查看内容" -> submit("cat ${shq(l.path)}")
                "编辑（vi）" -> submit("vi ${shq(l.path)}")
                "发给模型" -> submit("send ${shq(l.path)}")
                // 只填前缀不直接发：用户还得打字问什么，路径省掉即可。
                "问模型（带这个文件）" -> fillInput("ask -f ${shq(l.path)} ")
                "复制路径" -> copyText(l.path)
                "浏览器预览" -> submit("open ${shq(l.path)}")
                else -> submit("rm ${shq(l.path)}")
            }
            true
        }
        pm.show()
    }

    private fun shq(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun copyText(s: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("term", s))
        append(Line("已复制：$s", Line.TIP))
    }

    private fun refreshHead() {
        b.toolbar.subtitle = "位置：" + engine.currentLabel() + " · 身份：" + engine.perm.label
        b.tvPerm.text = "身份：" + engine.perm.label
        b.tvPerm.setTextColor(
            getColor(
                when (engine.perm) {
                    Perm.NOROOT -> R.color.action_color
                    Perm.ADB -> R.color.conn_ok
                    Perm.ROOT -> R.color.err_text
                }
            )
        )
        b.tvPrompt.text = engine.currentLabel().take(12) + " $"
        b.btnAdb.text = if (engine.perm == Perm.ADB) "ADB 已生效" else "获取ADB权限"
        b.btnRoot.text = if (engine.perm == Perm.ROOT) "ROOT 已生效" else "获取root权限"
    }

    private fun append(l: Line) { appendAll(listOf(l)) }

    private fun appendAll(list: List<Line>) {
        if (list.isEmpty()) return
        // 另起新行就不再往流式那行里并字，免得后面的输出串进行尾。
        streamIdx = -1
        lines.addAll(list)
        while (lines.size > 900) lines.subList(0, lines.size - 900).clear()
        logAdapter.notifyItemRangeInserted(lines.size - list.size, list.size)
        b.rvLog.scrollToPosition(lines.size - 1)
    }

    private fun clearLog() {
        val n = lines.size
        lines.clear()
        logAdapter.notifyItemRangeRemoved(0, n)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 77) submit("ls")
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private inner class LogAdapter : RecyclerView.Adapter<LogHolder>() {
        override fun onCreateViewHolder(parent: android.view.ViewGroup, state: Int): LogHolder =
            LogHolder(ItemTermLineBinding.inflate(layoutInflater, parent, false))

        override fun getItemCount(): Int = lines.size

        override fun onBindViewHolder(h: LogHolder, pos: Int) {
            val l = lines[pos]
            h.tv.text = l.text
            h.tv.setTextColor(
                getColor(
                    when (l.kind) {
                        Line.CMD -> R.color.primary
                        Line.ERR -> R.color.err_text
                        Line.TIP -> R.color.note_text
                        Line.DIR -> R.color.primary
                        else -> R.color.code_fg
                    }
                )
            )
            val clickable = (l.kind == Line.FILE || l.kind == Line.DIR) && l.path.isNotBlank()
            h.tv.setBackgroundResource(
                if (clickable || l.kind == Line.CMD) android.R.drawable.list_selector_background else 0
            )
            h.tv.setOnClickListener { if (clickable) onLineTap(l, h.tv) else b.etCmd.requestFocus() }
        }
    }

    private class LogHolder(binding: ItemTermLineBinding) : RecyclerView.ViewHolder(binding.root) {
        val tv: TextView = binding.tvLine
    }
}
