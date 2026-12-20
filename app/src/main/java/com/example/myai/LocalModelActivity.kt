package com.example.myai

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.myai.data.ModelConfig
import com.example.myai.data.Store
import com.example.myai.databinding.ActivityLocalModelBinding
import com.example.myai.databinding.ItemLocalModelBinding
import com.example.myai.net.LocalServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 本地模型管理页：选主模型 + 选视觉文件 → 点保存 → 合成一条模型记录。
 *
 * 主模型和 mmproj 是同一条记录的两个字段（localPath / mmprojPath），
 * 视觉文件不单独成条，否则模型列表里会出现选不了的“半条模型”。
 */
class LocalModelActivity : AppCompatActivity() {

    private lateinit var b: ActivityLocalModelBinding
    private lateinit var adapter: LocalModelAdapter

    // 选好但还没保存的文件（只有保存时才真正复制进私有目录）
    private var pendingMainUri: Uri? = null
    private var pendingMainName: String? = null
    private var pendingMainSize: Long = 0L
    private var pendingVisionUri: Uri? = null
    private var pendingVisionName: String? = null
    private var pendingVisionSize: Long = 0L
    private var busy = false
    /** 正在拉起服务的模型路径；空 = 没有在启动 */
    private var startingPath: String = ""

    private val pickMain = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = displayNameOf(uri) ?: "model-${System.currentTimeMillis()}.gguf"
            if (!name.lowercase().endsWith(".gguf")) {
                toast("请选择 .gguf 格式的模型文件")
                return@registerForActivityResult
            }
            pendingMainUri = uri
            pendingMainName = name
            pendingMainSize = sizeOf(uri)
            refreshPickers()
        }
    }

    private val pickVision = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = displayNameOf(uri) ?: "mmproj-${System.currentTimeMillis()}.gguf"
            if (!name.lowercase().endsWith(".gguf")) {
                toast("请选择 .gguf 格式的 mmproj 文件")
                return@registerForActivityResult
            }
            pendingVisionUri = uri
            pendingVisionName = name
            pendingVisionSize = sizeOf(uri)
            refreshPickers()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        com.example.myai.util.ThemeHelper.apply()
        enableEdgeToEdge()
        b = ActivityLocalModelBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.localRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        adapter = LocalModelAdapter()
        b.rvLocalModels.layoutManager = LinearLayoutManager(this)
        b.rvLocalModels.adapter = adapter

        b.cardMain.setOnClickListener {
            if (busy) return@setOnClickListener
            if (!ensureLib()) return@setOnClickListener
            pickMain.launch(arrayOf("*/*"))
        }
        b.cardVision.setOnClickListener {
            if (busy) return@setOnClickListener
            if (!ensureLib()) return@setOnClickListener
            pickVision.launch(arrayOf("*/*"))
        }
        b.btnSaveModel.setOnClickListener { save() }
        bindLanSwitch()

        migrateLegacyVision()
        refreshPickers()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        // 从对话页回来时服务可能已经起来了，顺便把可访问地址刷新出来
        if (::b.isInitialized) {
            refresh()
            refreshLanAddr()
        }
    }

    /** 手动启动一个本地模型：只有点这个按钮才会真正把权重读进内存。 */
    private fun startModel(m: ModelConfig) {
        if (startingPath.isNotBlank()) {
            toast("正在启动另一个模型，请稍候")
            return
        }
        startingPath = m.localPath
        refresh()
        lifecycleScope.launch {
            val effort = if (m.reasoningEffort.isBlank()) "" else m.reasoningEffort
            val r = runCatching { LocalServer.ensure(m, effort) }
            startingPath = ""
            r.onSuccess { url -> toast("已启动：$url") }
                .onFailure { toast("启动失败：${it.message}") }
            refresh()
            refreshLanAddr()
        }
    }

    /** 局域网访问开关：改完要重启服务才生效，所以直接把进程停掉，下次发消息自动按新参数拉起。 */
    private fun bindLanSwitch() {
        b.swLanAccess.isChecked = Store.config.localLanAccess
        refreshLanAddr()
        b.swLanAccess.setOnCheckedChangeListener { _, checked ->
            if (Store.config.localLanAccess == checked) return@setOnCheckedChangeListener
            // 绑定网卡在进程启动时就定了，必须重启才生效；但重启前先记住"本来在跑什么"，
            // 切完自动按新参数拉回来，否则模型看着是开着的，端口却没了、还得再发一条消息才能恢复。
            val wasRunning = LocalServer.isRunning
            val runningPath = LocalServer.runningModelPath
            Store.config.localLanAccess = checked
            Store.saveConfig()
            LocalServer.stop()
            refreshLanAddr()
            toast(
                if (checked) {
                    val ip = LocalServer.lanIpv4()
                    if (ip == null) "已开启，但没拿到手机局域网 IP，先确认连着 WiFi"
                    else "已开启，正在按新设置重启本地模型"
                } else {
                    "已关闭，只有本机 App 能调用"
                }
            )
            if (wasRunning) {
                val m = Store.models.firstOrNull { it.isLocal && it.localPath == runningPath }
                if (m != null) startModel(m) else refreshLanAddr()
            }
        }
    }

    private fun refreshLanAddr() {
        val url = LocalServer.lanUrl()
        if (url != null) {
            b.tvLanAddr.visibility = View.VISIBLE
            b.tvLanAddr.text = "电脑访问：$url"
        } else if (Store.config.localLanAccess) {
            b.tvLanAddr.visibility = View.VISIBLE
            val ip = LocalServer.lanIpv4()
            b.tvLanAddr.text = if (ip == null) "暂未获取到局域网 IP" else "端口在模型加载后分配，先发一条消息"
        } else {
            b.tvLanAddr.visibility = View.GONE
        }
    }

    private fun ensureLib(): Boolean {
        if (LocalServer.isAvailable(this)) return true
        Toast.makeText(this, "本地推理程序未随包安装（当前设备 ABI 不支持）", Toast.LENGTH_LONG).show()
        return false
    }

    /** 旧版本把 mmproj 存成了独立条目，这里并回主模型，避免列表里出现只能看不能选的项。 */
    private fun migrateLegacyVision() {
        val legacy = Store.models.filter { it.isLocal && it.localVision }
        if (legacy.isEmpty()) return
        for (v in legacy) {
            val host = Store.models.lastOrNull { it.isLocalChat }
            val attach = host != null && host.mmprojPath.isBlank()
            if (attach) host!!.mmprojPath = v.localPath
            if (!attach) runCatching { File(v.localPath).takeIf { it.exists() }?.delete() }
            Store.models.remove(v)
        }
        Store.saveModels()
    }

    private fun refreshPickers() {
        b.tvMainPicked.text = pendingMainName ?: "未选择"
        b.tvVisionPicked.text = pendingVisionName ?: "未选择（不配也能对话，只是看不了图）"
        b.btnSaveModel.isEnabled = !busy && pendingMainUri != null
        val canPick = !busy
        b.cardMain.isEnabled = canPick
        b.cardVision.isEnabled = canPick
    }

    private fun refresh() {
        val list = Store.models.filter { it.isLocal && !it.localVision }
        adapter.setData(list)
        val empty = list.isEmpty()
        b.tvLocalEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        b.rvLocalModels.visibility = if (empty) View.GONE else View.VISIBLE
    }

    // ---- 保存：两个文件一起落地，一条记录 ----

    private fun save() {
        val mainUri = pendingMainUri ?: return toast("请先选择主模型文件")
        val mainName = pendingMainName ?: return toast("请先选择主模型文件")
        val visionUri = pendingVisionUri
        val visionName = pendingVisionName

        busy = true
        refreshPickers()
        b.importProgressBox.visibility = View.VISIBLE
        b.pbImport.progress = 0
        b.tvImportState.text = "正在导入…"

        lifecycleScope.launch {
            val dir = File(filesDir, "models")
            dir.mkdirs()

            val mainFile = File(dir, mainName)
            // 有视觉文件时主模型占 0~80%，视觉占 80~100%
            val mainSpan = if (visionUri != null) 80 else 100
            val okMain = withContext(Dispatchers.IO) { copyInto(mainUri, mainFile, 0, mainSpan) }
            if (!okMain) {
                b.importProgressBox.visibility = View.GONE
                busy = false
                refreshPickers()
                toast("主模型导入失败，请检查文件是否可读")
                return@launch
            }

            var visionFile: File? = null
            if (visionUri != null && visionName != null) {
                val vf = File(dir, visionName)
                val okVision = withContext(Dispatchers.IO) { copyInto(visionUri, vf, mainSpan, 100 - mainSpan) }
                if (okVision) visionFile = vf else toast("视觉文件导入失败，已只保存主模型")
            }

            b.pbImport.progress = 100
            b.tvImportState.text = "保存完成"

            // 同一个主模型重复导入时更新旧记录，而不是堆出多条
            val existing = Store.models.firstOrNull { it.isLocal && !it.localVision && it.modelId == mainName }
            if (existing != null) {
                existing.localPath = mainFile.absolutePath
                if (visionFile != null) {
                    existing.mmprojPath = visionFile.absolutePath
                    existing.mmprojEnabled = true
                }
            } else {
                val cfg = ModelConfig(
                    displayName = mainName.removeSuffix(".gguf").removeSuffix(".GGUF"),
                    baseUrl = "local://model",
                    apiKey = "",
                    modelId = mainName,
                    contextWindow = 2048,
                    isLocal = true,
                    localPath = mainFile.absolutePath,
                    mmprojPath = visionFile?.absolutePath ?: "",
                    mmprojEnabled = visionFile != null,
                    localVision = false,
                )
                Store.models.add(cfg)
            }
            Store.saveModels()

            pendingMainUri = null
            pendingMainName = null
            pendingMainSize = 0L
            pendingVisionUri = null
            pendingVisionName = null
            pendingVisionSize = 0L
            busy = false
            setResult(RESULT_OK)
            refreshPickers()
            refresh()

            b.root.postDelayed({
                if (!isFinishing) b.importProgressBox.visibility = View.GONE
            }, 1200)
        }
    }

    /** 逐块复制并在 [base]~[base+span] 的区间里回报进度；返回是否成功。 */
    private suspend fun copyInto(uri: Uri, target: File, base: Int, span: Int): Boolean {
        return try {
            val total = sizeOf(uri)
            // 同名同大小的文件已经在私有目录了（重复导入同一模型），直接复用，不再拷一遍
            if (total > 0 && target.isFile && target.length() == total) {
                withContext(Dispatchers.Main) {
                    b.pbImport.progress = base + span
                    b.tvImportState.text = "已在本地，跳过复制：${target.name}"
                }
                return true
            }
            var copied = 0L
            var lastPct = -1
            contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { out ->
                    val buf = ByteArray(1 shl 20)
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        out.write(buf, 0, r)
                        copied += r
                        val pct = if (total > 0) {
                            base + (copied * span / total).toInt().coerceIn(0, span)
                        } else {
                            base
                        }
                        if (pct != lastPct) {
                            lastPct = pct
                            withContext(Dispatchers.Main) {
                                b.pbImport.progress = pct
                                b.tvImportState.text =
                                    if (total > 0) "正在导入… $pct%（${mb(copied)} / ${mb(total)}）"
                                    else "正在导入… ${mb(copied)}"
                            }
                        }
                    }
                }
            } ?: return false
            target.length() > 1024L * 1024L
        } catch (t: Throwable) {
            runCatching { target.delete() }
            false
        }
    }

    private fun displayNameOf(uri: Uri): String? {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) return c.getString(0)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun sizeOf(uri: Uri): Long {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
            }
        }
        return 0L
    }

    private fun mb(bytes: Long): String =
        if (bytes >= 1024L * 1024L * 1024L) String.format("%.2f GB", bytes / 1073741824.0)
        else String.format("%.0f MB", bytes / 1048576.0)

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---- 列表 ----

    inner class LocalModelAdapter : RecyclerView.Adapter<LocalModelAdapter.Holder>() {

        private val items = ArrayList<ModelConfig>()
        private var openedRow: com.example.myai.ui.SwipeRevealLayout? = null

        fun setData(list: List<ModelConfig>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        inner class Holder(val binding: ItemLocalModelBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemLocalModelBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val m = items[position]
            val root = holder.binding.root as com.example.myai.ui.SwipeRevealLayout
            val file = File(m.localPath)
            val sizeText = if (file.exists()) mb(file.length()) else "文件丢失"
            val running = LocalServer.isRunning && LocalServer.runningModelPath == m.localPath

            root.close()
            holder.binding.tvLocalName.text = m.label()

            val parts = ArrayList<String>()
            if (running) parts.add("运行中")
            parts.add(sizeText)
            parts.add("${m.contextWindow} 上下文")
            parts.add("KV ${m.validKvCacheType().uppercase()}")
            if (m.mmprojPath.isBlank()) {
                parts.add("仅文字")
            } else if (!m.mmprojEnabled) {
                parts.add("视觉文件已关闭")
            } else {
                val vf = File(m.mmprojPath)
                parts.add(if (vf.exists()) "已配视觉 ${mb(vf.length())}" else "视觉文件丢失")
            }
            if (!file.exists()) parts.add("文件缺失，请重新导入")
            holder.binding.tvLocalMeta.text = parts.joinToString(" · ")

            holder.binding.btnParamsItem.setOnClickListener { showParams(m) }
            holder.binding.btnDeleteItem.setOnClickListener { confirmDelete(m) }

            holder.binding.btnStartItem.text = when {
                startingPath == m.localPath -> "启动中…"
                running -> "关闭"
                else -> "启动"
            }
            holder.binding.btnStartItem.setOnClickListener {
                if (startingPath == m.localPath) return@setOnClickListener
                if (running) {
                    LocalServer.stop()
                    toast("已关闭：${m.label()}")
                    refresh()
                    refreshLanAddr()
                } else {
                    startModel(m)
                }
            }

            holder.binding.itemContent.setOnClickListener {
                if (root.isOpened()) root.close() else showDetail(m)
            }

            root.onOpenedListener = { who ->
                openedRow?.let { if (it !== who) it.close() }
                openedRow = who
            }
        }

        override fun onViewRecycled(holder: Holder) {
            (holder.itemView as? com.example.myai.ui.SwipeRevealLayout)?.close()
            super.onViewRecycled(holder)
        }
    }

    /** 本地模型只暴露基础运行参数：上下文、KV 缓存质量、是否加载 mmproj；线程、采样等高级项不放到这里。 */
    private fun showParams(m: ModelConfig) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }

        val tvContext = TextView(this).apply {
            text = "上下文长度（tokens，512~32768）"
            textSize = 14f
            setPadding(0, dp(8), 0, dp(6))
        }
        val etContext = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(m.contextWindow.toString())
        }

        val tvKv = TextView(this).apply {
            text = "KV 缓存质量"
            textSize = 14f
            setPadding(0, dp(16), 0, dp(6))
        }
        val kvValues = listOf("f16", "q8_0", "q4_0")
        val kvLabels = listOf("高精度 F16（更占内存）", "均衡 Q8_0（推荐）", "省内存 Q4_0（质量略降）")
        val spinnerKv = Spinner(this)
        spinnerKv.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, kvLabels)
        spinnerKv.setSelection(kvValues.indexOf(m.validKvCacheType()).coerceAtLeast(0))

        val cbMmproj = CheckBox(this).apply {
            text = if (m.mmprojPath.isBlank()) "未配置视觉文件（mmproj）" else "启用视觉文件（mmproj）"
            isChecked = m.mmprojEnabled && m.mmprojPath.isNotBlank()
            isEnabled = m.mmprojPath.isNotBlank()
        }

        val note = TextView(this).apply {
            text = "保存后下次启动本地模型时生效；正在运行的模型会按新参数重启。"
            textSize = 12f
            setPadding(0, dp(16), 0, 0)
        }

        root.addView(tvContext)
        root.addView(etContext)
        root.addView(tvKv)
        root.addView(spinnerKv)
        root.addView(cbMmproj)
        root.addView(note)

        val dialog = AlertDialog.Builder(this)
            .setTitle("模型参数 · ${m.label()}")
            .setView(root)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val tokens = etContext.text.toString().trim().toIntOrNull()
                if (tokens == null || tokens !in 512..32768) {
                    toast("上下文请填 512~32768 的整数")
                    return@setOnClickListener
                }
                m.contextWindow = tokens
                m.kvCacheType = kvValues[spinnerKv.selectedItemPosition]
                m.mmprojEnabled = m.mmprojPath.isNotBlank() && cbMmproj.isChecked
                Store.saveModels()
                refresh()
                toast("参数已保存，下次启动时生效")
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun showDetail(m: ModelConfig) {
        val f = File(m.localPath)
        val lines = buildList {
            add("主模型：${m.localPath}")
            add("大小：${if (f.exists()) mb(f.length()) else "文件缺失"}")
            add("上下文：${m.contextWindow} tokens")
            add("KV 缓存：${m.validKvCacheType().uppercase()}")
            add("推理线程：${LocalServer.THREADS}")
            if (m.mmprojPath.isNotBlank()) {
                add("视觉文件：${m.mmprojPath}")
                add(if (m.mmprojEnabled) "mmproj 已启用；是否允许发图给它，仍以模型配置里的“支持视觉”勾选为准" else "mmproj 已在参数中关闭，启动时不会加载")
            }
            add("\n选中它后，在模型一/模型二里就能像普通模型一样对话（不联网）。")
        }
        AlertDialog.Builder(this)
            .setTitle(m.label())
            .setMessage(lines.joinToString("\n"))
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun confirmDelete(m: ModelConfig) {
        val withVision = m.mmprojPath.isNotBlank()
        AlertDialog.Builder(this)
            .setTitle("删除模型")
            .setMessage(
                "确定删除「${m.label()}」吗？\n" +
                        (if (withVision) "主模型和配套的视觉文件都会被删掉，" else "") +
                        "手机上不再占用空间。"
            )
            .setPositiveButton("删除") { _, _ -> doDelete(m) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doDelete(m: ModelConfig) {
        // 正在跑的就是它就先停服务，否则子进程还攥着文件句柄删不掉
        if (LocalServer.isRunning && LocalServer.runningModelPath == m.localPath) LocalServer.stop()

        runCatching { File(m.localPath).takeIf { it.exists() }?.delete() }
        if (m.mmprojPath.isNotBlank()) {
            runCatching { File(m.mmprojPath).takeIf { it.exists() }?.delete() }
        }

        Store.models.remove(m)
        Store.saveModels()
        setResult(RESULT_OK)
        refresh()
        toast("已删除")
    }
}