package com.example.myai

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.myai.data.Store
import com.example.myai.databinding.ActivityModelListBinding
import com.example.myai.databinding.ItemProviderModelBinding
import com.example.myai.net.ChatApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.TimeUnit

/**
 * 列出某个供应商（BaseURL）下的全部模型名，每个后面带「复制」，省得手打模型 ID。
 *
 * 走的是 OpenAI 兼容的 GET {BaseURL}/models，返回体按 data/models/裸数组三种常见形状解析。
 * 纯只读：不改任何配置，也不保存输入的 Key。
 */
class ModelListActivity : AppCompatActivity() {

    companion object {
        /** 每次打开都是空白页，不预填任何供应商信息。 */
        fun intent(context: Context): Intent = Intent(context, ModelListActivity::class.java)
    }

    private lateinit var b: ActivityModelListBinding
    private val adapter = ModelAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        b = ActivityModelListBinding.inflate(layoutInflater)
        setContentView(b.root)

        // 整屏会顶到状态栏和手势条底下，让开这两块，否则标题被通知栏压住、最后一行被导航键压住
        ViewCompat.setOnApplyWindowInsetsListener(b.modelListRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        b.toolbar.setNavigationOnClickListener { finish() }

        b.rvProviderModels.layoutManager = LinearLayoutManager(this)
        b.rvProviderModels.adapter = adapter

        b.btnFetch.setOnClickListener { loadModels() }
        // API Key 尾部小眼睛，和「模型与设置」里那几个密钥框一样：点一下明文/密文互切
        com.example.myai.widget.SecretToggle.attach(b.etListApiKey)
        if (b.etListBaseUrl.text.isNullOrBlank()) b.etListBaseUrl.requestFocus()
    }

    private fun loadModels() {
        val base = b.etListBaseUrl.text?.toString()?.trim().orEmpty()
        if (base.isEmpty()) {
            Toast.makeText(this, "先填 BaseURL", Toast.LENGTH_SHORT).show()
            return
        }
        if (!base.startsWith("http://", true) && !base.startsWith("https://", true)) {
            Toast.makeText(this, "BaseURL 要以 http:// 或 https:// 开头", Toast.LENGTH_SHORT).show()
            return
        }
        hideKeyboard()

        val apiKey = b.etListApiKey.text?.toString()?.trim().orEmpty()
        b.btnFetch.isEnabled = false
        b.tvListStatus.text = "正在请求 $base/models …"

        lifecycleScope.launch {
            val (ids, problem) = fetchModels(base, apiKey, Store.config.proxy)
            b.btnFetch.isEnabled = true
            adapter.submit(ids)
            b.tvListStatus.text = when {
                ids.isNotEmpty() -> "共 ${ids.size} 个模型，点右侧「复制」取名字"
                else -> problem ?: "没有拿到模型列表"
            }
        }
    }

    private suspend fun fetchModels(base: String, apiKey: String, proxyUrl: String): Pair<List<String>, String?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val client = ChatApi.buildClient(proxyUrl).newBuilder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .build()
                val builder = Request.Builder().url(base.trimEnd('/') + "/models").get()
                if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
                client.newCall(builder.build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        emptyList<String>() to "请求失败：HTTP ${resp.code}\n${body.take(300)}"
                    } else {
                        val ids = parseModelIds(body)
                        if (ids.isEmpty()) {
                            emptyList<String>() to "请求成功但没解析出模型名，原始返回：\n${body.take(300)}"
                        } else {
                            ids to null
                        }
                    }
                }
            }.getOrElse { e ->
                emptyList<String>() to "连不上：${e.message ?: e.javaClass.simpleName}"
            }
        }

    /** 兼容 {"data":[{"id":"…"}]}、{"models":[…]}、直接返回数组三种写法。 */
    private fun parseModelIds(body: String): List<String> {
        val out = mutableListOf<String>()
        runCatching {
            val root = JSONTokener(body).nextValue()
            val array: JSONArray = when (root) {
                is JSONArray -> root
                is JSONObject -> root.optJSONArray("data") ?: root.optJSONArray("models") ?: JSONArray()
                else -> JSONArray()
            }
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i)
                val id = if (obj != null) {
                    obj.optString("id").ifBlank { obj.optString("name") }.ifBlank { obj.optString("model") }
                } else {
                    array.optString(i)
                }
                if (id.isNotBlank() && !out.contains(id)) out.add(id)
            }
        }
        return out
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(b.etListBaseUrl.windowToken, 0)
    }

    private fun copyModelName(name: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("模型名", name))
        Toast.makeText(this, "已复制：$name", Toast.LENGTH_SHORT).show()
    }

    private inner class ModelAdapter : RecyclerView.Adapter<ModelAdapter.VH>() {

        private val items = mutableListOf<String>()

        fun submit(list: List<String>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        inner class VH(val binding: ItemProviderModelBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemProviderModelBinding.inflate(layoutInflater, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val name = items[position]
            holder.binding.tvModelName.text = name
            holder.binding.btnCopyModel.setOnClickListener { copyModelName(name) }
            // 名字本身也能点，省得每次瞄那个小按钮
            holder.binding.root.setOnClickListener { copyModelName(name) }
        }
    }
}