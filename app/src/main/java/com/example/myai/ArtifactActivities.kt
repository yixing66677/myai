package com.example.myai

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.annotation.ColorRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.myai.data.Artifacts
import com.example.myai.data.Store
import com.example.myai.util.Format
import com.example.myai.util.ThemeHelper

/**
 * 对话产物面板：模型产出/改过的 txt、html 都列在这里。
 * 点一行进查看页；长按出「预览 / 重命名 / 删除」。入口在主页三点菜单的「Token 统计」下方。
 */
class ArtifactListActivity : AppCompatActivity() {

    private lateinit var col: LinearLayout
    private lateinit var empty: TextView
    private lateinit var subtitle: TextView
    /** 当前会话 id：产物按会话隔离，只看本对话的；为空则显示全部。 */
    private var conv: String = ""
    /** 当前左滑打开的那一行：打开新的要把旧的收回去。 */
    private var openedRow: com.example.myai.ui.SwipeRevealLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Store.init(this)
        ThemeHelper.apply()
        conv = intent.getStringExtra("conv").orEmpty()
        setContentView(build())
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun build(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(c(R.color.chat_bg))
        }
        root.addView(topBar(this, "对话产物") { finish() }.also { bar ->
            subtitle = TextView(this).apply {
                textSize = 12f
                setTextColor(c(R.color.text_secondary))
            }
            (bar as LinearLayout).addView(subtitle)
        })
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(24))
        }
        empty = TextView(this).apply {
            text = "这个对话还没有产物。\n\n模型把结果写成文本文件（txt、html、js、json、md、css、py……）时会存进这里，你上传的文本附件也会自动同步一份。产物按对话分开存放。"
            textSize = 14f
            setTextColor(c(R.color.text_secondary))
            setPadding(dp(4), dp(20), dp(4), 0)
        }
        scroll.addView(col)
        root.addView(scroll)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        return root
    }

    private fun refresh() {
        col.removeAllViews()
        openedRow = null
        val list = if (conv.isBlank()) Artifacts.all() else Artifacts.all(conv)
        subtitle.text = " ${list.size} 个"
        if (list.isEmpty()) {
            col.addView(empty)
            return
        }
        val autoCount = list.count { it.src == "auto" }
        if (autoCount > 0) col.addView(cleanupBanner(autoCount))
        list.forEach { addRow(it) }
    }

    /**
     * 以前回答里的代码块被自动收成产物，堆在列表里没人要。自动收集已经去掉，
     * 这里给一个一次性清理入口：只删 src=auto 的，模型保存的和附件同步过来的都不动。
     */
    private fun cleanupBanner(n: Int): View = TextView(this).apply {
        text = "有 $n 个以前自动收集的旧产物（代码块） · 清理"
        textSize = 13f
        setTextColor(c(R.color.action_color))
        setPadding(dp(4), dp(8), dp(4), dp(12))
        setOnClickListener {
            AlertDialog.Builder(this@ArtifactListActivity)
                .setTitle("清理 $n 个旧产物？")
                .setMessage("只删以前自动收集的代码块产物；模型主动保存的和你上传的附件都不动。删了不能恢复。")
                .setPositiveButton("清理") { _, _ ->
                    val targets = (if (conv.isBlank()) Artifacts.all() else Artifacts.all(conv))
                        .filter { it.src == "auto" }
                    var k = 0
                    targets.forEach { if (Artifacts.delete(it.id)) k++ }
                    Toast.makeText(this@ArtifactListActivity, "已清理 $k 个", Toast.LENGTH_SHORT).show()
                    refresh()
                }
                .setNegativeButton("取消", null).show()
        }
    }

    private fun addRow(a: Artifacts.Artifact) {
        val row = layoutInflater.inflate(R.layout.item_artifact_row, col, false)
        row.findViewById<TextView>(R.id.tvName).apply {
            text = a.name
            setOnClickListener { open(a.id) }
            setOnLongClickListener { menu(a.id); true }
        }
        row.findViewById<TextView>(R.id.tvMeta).apply {
            text = buildString {
                append(a.lang)
                append(" · ").append(a.lines).append(" 行")
                append(" · ").append(Format.fullTime(a.updated))
                if (a.src == "auto") append(" · 自动收集")
                if (a.src == "attach") append(" · 来自附件")
            }
        }
        // 整块内容都能点进正文；左滑交给 SwipeRevealLayout 处理
        row.findViewById<View>(R.id.itemContent).apply {
            setOnClickListener { open(a.id) }
            setOnLongClickListener { menu(a.id); true }
        }
        row.findViewById<TextView>(R.id.btnExport).setOnClickListener {
            (row as? com.example.myai.ui.SwipeRevealLayout)?.close()
            export(a.id)
        }
        row.findViewById<TextView>(R.id.btnDelete).setOnClickListener {
            (row as? com.example.myai.ui.SwipeRevealLayout)?.close()
            confirmDelete(a.id)
        }
        (row as? com.example.myai.ui.SwipeRevealLayout)?.onOpenedListener = { opened ->
            if (openedRow !== opened) {
                openedRow?.close()
                openedRow = opened
            }
        }
        col.addView(row)
    }

    private fun open(id: String) {
        startActivity(Intent(this, ArtifactViewActivity::class.java).putExtra("id", id))
    }

    private fun menu(id: String) {
        val a = Artifacts.get(id) ?: return
        val options = ArrayList<String>()
        if (a.lang == "html") options.add("预览网页")
        if (a.origin.isNotBlank()) options.add("写回原文件")
        options.add("导出到 Download")
        options.add("重命名")
        options.add("删除")
        AlertDialog.Builder(this).setTitle(a.name)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "预览网页" -> BrowserActivity.preview(this, a.content)
                    "写回原文件" -> writeBackArtifact(this, a)
                    "导出到 Download" -> export(a.id)
                    "重命名" -> renameDialog(a.id)
                    "删除" -> confirmDelete(a.id)
                }
            }.show()
    }

    /**
     * 导出到公共目录 Download/myai/files/：私有目录里的产物只有 App 自己能读，
     * 导出后系统文件管理器、电脑拷文件、别的编辑器都能直接打开。重名会自动加 (1)(2)，不覆盖。
     */
    private fun export(id: String) {
        Artifacts.get(id)?.let { exportArtifact(this, it) }
    }

    private fun mimeFor(lang: String): String = mimeOf(lang)

    private fun renameDialog(id: String) {
        val a = Artifacts.get(id) ?: return
        val et = android.widget.EditText(this).apply {
            setText(a.name)
            setSelection(text.length)
        }
        AlertDialog.Builder(this).setTitle("重命名")
            .setView(et)
            .setPositiveButton("保存") { _, _ ->
                Artifacts.rename(id, et.text.toString())
                refresh()
            }
            .setNegativeButton("取消", null).show()
    }

    private fun confirmDelete(id: String) {
        AlertDialog.Builder(this).setTitle("删除这个产物？")
            .setMessage("正文和它的改动记录都会删掉，不能恢复。")
            .setPositiveButton("删除") { _, _ ->
                Artifacts.delete(id)
                refresh()
            }
            .setNegativeButton("取消", null).show()
    }
}

/**
 * 产物正文查看页：带行号的等宽正文，html 还能直接预览。
 * 行号就是模型的 artifact_read 看到的那个行号，方便用户核对模型说的「第 6 行」到底是哪一行。
 */
class ArtifactViewActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Store.init(this)
        ThemeHelper.apply()
        val id = intent.getStringExtra("id").orEmpty()
        val art = Artifacts.get(id)
        if (art == null) {
            Toast.makeText(this, "产物不存在或已删除", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(c(R.color.chat_bg))
        }
        // 顶栏只放返回 + 文件名；操作按钮和信息单独一行，长文件名也不会把按钮挤掉
        val bar = topBar(this, art.name) { finish() }
        root.addView(bar)
        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(12), 0)
        }
        tools.addView(action(this, "复制") { copyArtifact(this, art) })
        if (art.origin.isNotBlank()) {
            tools.addView(action(this, "写回原文件") { writeBackArtifact(this, art) })
        }
        tools.addView(action(this, "导出") { exportArtifact(this, art) })
        if (art.lang == "html") {
            tools.addView(action(this, "预览") { BrowserActivity.preview(this, art.content) })
        }
        tools.addView(action(this, "删除") {
            AlertDialog.Builder(this).setTitle("删除这个产物？")
                .setMessage("正文和它的改动记录都会删掉，不能恢复。")
                .setPositiveButton("删除") { _, _ ->
                    Artifacts.delete(art.id)
                    finish()
                }
                .setNegativeButton("取消", null).show()
        })
        tools.addView(TextView(this).apply {
            text = "${art.lines} 行 · ${art.chars} 字"
            textSize = 12f
            setTextColor(c(R.color.text_secondary))
            setPadding(dp(6), 0, 0, 0)
        })
        // 按钮再宽也只在按钮行里横向滚动，不会截断
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tools)
        })

        // 竖向用 ScrollView 真正上下滚；横向交给「只认明显横向手势」的 SoftHorizontalScrollView，
        // 免得手指稍微斜一点上下滑就被抢成左右滑。
        val vscroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val hscroll = com.example.myai.ui.SoftHorizontalScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val lines = Artifacts.linesOf(art.content)
        // 十万行的文件不整篇塞进一个 TextView（会卡住界面），只画前 3 万行；模型按行改不受影响
        val shown = if (lines.size > 30_000) lines.take(30_000) else lines
        val width = shown.size.toString().length.coerceAtLeast(2)
        val body = StringBuilder()
        shown.forEachIndexed { i, t ->
            body.append((i + 1).toString().padStart(width, ' ')).append(" │ ").append(t).append('\n')
        }
        if (shown.size < lines.size) {
            body.append("… 只显示前 ${shown.size} 行，全文共 ${lines.size} 行（模型改文件不受影响；要全量看请用「导出」）\n")
        }
        hscroll.addView(TextView(this).apply {
            text = body.toString().trimEnd('\n')
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(c(R.color.text_primary))
            setTextIsSelectable(true)
            setPadding(dp(12), dp(10), dp(12), dp(24))
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        vscroll.addView(hscroll)
        root.addView(vscroll)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
    }
}

/**
 * 一次改动的详情：删除的行红底、新增的行绿底、没动的相邻行按上下文灰字。
 * 数据来自 Artifacts 里那条 Edit（只存最近 200 次，太老的会提示已清理）。
 */
class ArtifactDiffActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Store.init(this)
        ThemeHelper.apply()
        val editId = intent.getStringExtra("edit").orEmpty()
        val edit = Artifacts.edit(editId)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(c(R.color.chat_bg))
        }
        val bar = topBar(this, edit?.name ?: "改动") { finish() }
        // 能回退（存了旧全文、没回退过）才显示按钮
        if (edit != null && edit.undoable && !edit.undone && edit.beforeChars > 0) {
            bar.addView(action(this, "回退") { confirmUndo(editId) })
        }
        root.addView(bar)
        val head = TextView(this).apply {
            text = when {
                edit == null -> "改动记录已清理（只保留最近的改动）"
                edit.undone -> "+${edit.add} 行   −${edit.del} 行   ·   已回退过   ·   ${Format.fullTime(edit.ts)}"
                else -> buildString {
                    append("+${edit.add} 行   ")
                    append("−${edit.del} 行")
                    append("   ·   ").append(Format.fullTime(edit.ts))
                    if (!edit.undoable || edit.beforeChars == 0) append("   ·   不可回退（旧全文已清理）")
                }
            }
            textSize = 13f
            setPadding(dp(16), dp(6), dp(16), dp(10))
            setTextColor(if (edit == null) c(R.color.text_secondary) else c(R.color.text_primary))
        }
        root.addView(head)
        // 两列行号的说明：左列是改动前的行号，右列是改动后的行号，哪边空就是「改完/改前没有这一行」
        root.addView(TextView(this).apply {
            text = "行号：左＝改动前　右＝改动后（空白表示这一侧没有这一行）"
            textSize = 11.5f
            setPadding(dp(16), 0, dp(16), dp(6))
            setTextColor(c(R.color.text_hint))
        })

        // 竖向 ScrollView 负责上下滚；横向用软拦截控件，斜一点不会把上下滑抢成左右滑。
        val vscroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val hscroll = com.example.myai.ui.SoftHorizontalScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val rows = edit?.let { Artifacts.rowsOf(it) }.orEmpty()
        // 超大 diff（几万行）只画前 6000 行，避免一屏塞几万个 span 卡死
        val shownRows = if (rows.size > 6000) rows.take(6000) else rows
        if (rows.size > 600) {
            // 大 diff 不再逐行建 View，直接拼一段带色块的文本，滚动才不卡
            hscroll.addView(TextView(this).apply {
                text = buildString {
                    append(diffSpans(shownRows))
                    if (shownRows.size < rows.size) {
                        append("\n… 只显示前 ${shownRows.size} 行，这次改动共 ${rows.size} 行\n")
                    }
                }
                textSize = 12.5f
                typeface = Typeface.MONOSPACE
                setTextColor(c(R.color.text_primary))
                setTextIsSelectable(true)
                setPadding(dp(10), dp(6), dp(16), dp(24))
                setLineSpacing(dp(3).toFloat(), 1f)
            })
        } else {
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            rows.forEach { row -> col.addView(diffRow(row)) }
            hscroll.addView(col)
        }
        vscroll.addView(hscroll)
        root.addView(vscroll)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
    }

    /** 回退确认：正文恢复成这次改动之前的内容，并产生一条新的改动记录（回退本身也能再撤回）。 */
    private fun confirmUndo(editId: String) {
        AlertDialog.Builder(this)
            .setTitle("回退到这次改动前？")
            .setMessage("正文会恢复成这次改动之前的内容，并生成一条新的改动记录。\n\n只改这个对话产物，不会碰你附加的原文件。")
            .setPositiveButton("回退") { _, _ ->
                val r = Artifacts.undo(editId)
                val msg = if (r.error != null) r.error else "已回退：现在 ${r.art?.lines ?: 0} 行"
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                if (r.error == null) recreate()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 一行 diff 的控件版（行数 600 以内时用，带真实的行号列）。 */
    private fun diffRow(row: Artifacts.Row): View {
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(2), dp(12), dp(2))
            when (row.kind) {
                "-" -> setBackgroundColor(Color.parseColor("#33F44336"))
                "+" -> setBackgroundColor(Color.parseColor("#3334C759"))
            }
        }
        if (row.kind == "…") {
            line.addView(TextView(this).apply {
                text = "⋯ ⋯ ⋯"
                textSize = 12f
                setTextColor(c(R.color.text_hint))
                setPadding(dp(8), dp(6), 0, dp(6))
            })
            return line
        }
        line.addView(TextView(this).apply {
            text = if (row.no > 0) row.no.toString() else ""
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(c(R.color.text_secondary))
            gravity = Gravity.END
            minWidth = dp(32)
            setPadding(0, dp(2), dp(6), dp(2))
        })
        line.addView(TextView(this).apply {
            text = if (row.no2 > 0) row.no2.toString() else ""
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(c(R.color.text_secondary))
            gravity = Gravity.END
            minWidth = dp(32)
            setPadding(0, dp(2), dp(8), dp(2))
        })
        line.addView(TextView(this).apply {
            text = when (row.kind) {
                "-" -> "− ${row.text}"
                "+" -> "+ ${row.text}"
                else -> "  ${row.text}"
            }
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(
                when (row.kind) {
                    "-" -> Color.parseColor("#E5484D")
                    "+" -> Color.parseColor("#1F9D55")
                    else -> c(R.color.text_secondary)
                }
            )
            maxLines = 1
            setPadding(0, dp(2), dp(12), dp(2))
        })
        return line
    }

    /** 大 diff 的文本版：一行一段，红底/绿底 + 行号，拼成一个 TextView 里的富文本。 */
    private fun diffSpans(rows: List<Artifacts.Row>): CharSequence {
        val sb = android.text.SpannableStringBuilder()
        val w1 = (rows.maxOfOrNull { it.no } ?: 0).toString().length.coerceAtLeast(2)
        val w2 = (rows.maxOfOrNull { it.no2 } ?: 0).toString().length.coerceAtLeast(2)
        for (row in rows) {
            if (row.kind == "…") {
                sb.append("⋯ ⋯ ⋯\n")
                continue
            }
            val start = sb.length
            val no = if (row.no > 0) row.no.toString().padStart(w1, ' ') else " ".repeat(w1)
            val no2 = if (row.no2 > 0) row.no2.toString().padStart(w2, ' ') else " ".repeat(w2)
            val mark = when (row.kind) {
                "-" -> "− "
                "+" -> "+ "
                else -> "  "
            }
            sb.append(no).append(' ').append(no2).append(' ').append(mark).append(row.text).append('\n')
            val end = sb.length
            when (row.kind) {
                "-" -> {
                    sb.setSpan(
                        android.text.style.BackgroundColorSpan(Color.parseColor("#33F44336")),
                        start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    sb.setSpan(
                        android.text.style.ForegroundColorSpan(Color.parseColor("#E5484D")),
                        start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                "+" -> {
                    sb.setSpan(
                        android.text.style.BackgroundColorSpan(Color.parseColor("#3334C759")),
                        start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    sb.setSpan(
                        android.text.style.ForegroundColorSpan(Color.parseColor("#1F9D55")),
                        start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
        }
        return sb
    }
}

// ---- 三个页面共用的简易顶栏，不引 ViewBinding，省得再写三份 layout ----

/** 写回原文件：只有「来自附件」的产物有原文件 URI，直接把产物正文覆盖过去（不可撤销，先确认）。 */
private fun writeBackArtifact(activity: AppCompatActivity, a: Artifacts.Artifact) {
    val uriStr = a.origin
    if (uriStr.isBlank()) {
        Toast.makeText(activity, "这份产物没有对应的原文件（不是附件同步来的），改用「导出」拿文件", Toast.LENGTH_LONG).show()
        return
    }
    AlertDialog.Builder(activity)
        .setTitle("写回原文件？")
        .setMessage(
            "会用这份产物的正文（${a.chars} 字 / ${a.lines} 行）覆盖你当初附加的原文件内容。\n\n" +
                "不可撤销，原内容会被替换；只想留一份副本请用「导出」。"
        )
        .setPositiveButton("写回") { _, _ ->
            Thread {
                val ok = com.example.myai.util.AttachmentParser.writeText(
                    activity, android.net.Uri.parse(uriStr), a.content
                )
                activity.runOnUiThread {
                    if (!activity.isFinishing) Toast.makeText(
                        activity,
                        if (ok) "已写回原文件：${a.name}" else "写回失败：原文件权限可能已失效，请重新用📎附加该文件后再试",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }.start()
        }
        .setNegativeButton("取消", null)
        .show()
}

/** 复制：整篇正文进剪贴板。十万行的文件也照拷，只有剪贴板体积撑不住时才提示改用导出。 */
private fun copyArtifact(activity: AppCompatActivity, a: Artifacts.Artifact) {
    val full = Artifacts.get(a.id)?.content ?: a.content
    if (full.isEmpty()) {
        Toast.makeText(activity, "正文是空的，没有可复制的内容", Toast.LENGTH_SHORT).show()
        return
    }
    val ok = runCatching {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText(a.name, full))
    }.isSuccess
    Toast.makeText(
        activity,
        if (ok) "已复制全文（${full.length} 字）" else "复制失败：内容太大，请改用「导出」",
        Toast.LENGTH_SHORT
    ).show()
}

/** 导出：写一份 UTF-8 副本到公共 Download/myai/files/，后台线程写、主线程提示。 */
private fun exportArtifact(activity: AppCompatActivity, a: Artifacts.Artifact) {
    val bytes = a.content.toByteArray(Charsets.UTF_8)
    val name = a.name
    val mime = mimeOf(a.lang)
    Thread {
        val ok = com.example.myai.data.DownloadSaver.save(activity, name, mime, bytes, "files")
        activity.runOnUiThread {
            if (!activity.isFinishing) Toast.makeText(
                activity,
                if (ok) "已导出到 内部存储/Download/myai/files/（重名会自动加序号）" else "导出失败，请重试",
                Toast.LENGTH_LONG
            ).show()
        }
    }.start()
}

private fun mimeOf(lang: String): String = when (lang.lowercase()) {
    "html" -> "text/html"
    "js" -> "application/javascript"
    "ts" -> "application/typescript"
    "json" -> "application/json"
    "css" -> "text/css"
    "xml" -> "text/xml"
    "svg" -> "image/svg+xml"
    "md" -> "text/markdown"
    "csv" -> "text/csv"
    "yaml" -> "text/yaml"
    "py" -> "text/x-python"
    "java" -> "text/x-java"
    "sh" -> "application/x-sh"
    else -> "text/plain"
}

private fun Context.c(@ColorRes id: Int) = ContextCompat.getColor(this, id)

private fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

private fun topBar(ctx: Context, title: String, onBack: () -> Unit): LinearLayout {
    val bar = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dp(6), ctx.dp(4), ctx.dp(12), ctx.dp(4))
        minimumHeight = ctx.dp(54)
    }
    bar.addView(ImageButton(ctx).apply {
        setImageResource(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        background = null
        setColorFilter(ctx.c(R.color.text_primary))
        setPadding(ctx.dp(10), ctx.dp(10), ctx.dp(10), ctx.dp(10))
        setOnClickListener { onBack() }
    })
    bar.addView(TextView(ctx).apply {
        text = title
        textSize = 17f
        setTypeface(null, Typeface.BOLD)
        setTextColor(ctx.c(R.color.text_primary))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.MIDDLE
        setPadding(ctx.dp(4), 0, ctx.dp(6), 0)
    })
    bar.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
    return bar
}

private fun action(ctx: Context, label: String, onClick: () -> Unit): TextView =
    TextView(ctx).apply {
        text = label
        textSize = 14f
        setTextColor(ctx.c(R.color.action_color))
        setPadding(ctx.dp(8), ctx.dp(10), ctx.dp(8), ctx.dp(10))
        setOnClickListener { onClick() }
    }
