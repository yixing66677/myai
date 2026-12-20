package com.example.myai

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.myai.data.Session
import com.example.myai.data.SessionMessage
import com.example.myai.data.Store
import com.example.myai.databinding.ActivitySearchBinding
import com.example.myai.databinding.ItemSearchHeaderBinding
import com.example.myai.databinding.ItemSearchHitBinding
import com.example.myai.util.Format

/**
 * 跨会话搜索页（对应 PC 版搜索覆盖层）：
 * 关键词实时匹配所有历史会话消息，按会话分组展示；
 * 点击命中项返回主界面并定位到对应消息（闪烁提示）。
 */
class SearchActivity : AppCompatActivity() {

    private lateinit var b: ActivitySearchBinding
    private lateinit var adapter: ResultAdapter

    private sealed class Row {
        class Header(val session: Session) : Row()
        class Hit(val session: Session, val msgIndex: Int, val msg: SessionMessage) : Row()
    }

    private val rows = mutableListOf<Row>()
    private var query = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        b = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(b.root)
        Store.init(this)

        ViewCompat.setOnApplyWindowInsetsListener(b.searchRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        adapter = ResultAdapter()
        b.rvSearchResults.layoutManager = LinearLayoutManager(this)
        b.rvSearchResults.adapter = adapter

        b.btnSearchBack.setOnClickListener { finish() }
        b.btnSearchCancel.setOnClickListener { finish() }

        b.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                doSearch(s?.toString()?.trim() ?: "")
            }
        })

        // 进入即聚焦并弹出键盘
        b.etSearch.post {
            b.etSearch.requestFocus()
            WindowCompat.getInsetsController(window, b.etSearch).show(WindowInsetsCompat.Type.ime())
        }
    }

    private fun doSearch(q: String) {
        query = q
        rows.clear()
        if (q.isEmpty()) {
            b.tvSearchEmpty.text = "输入关键词以搜索历史聊天记录"
            b.tvSearchEmpty.visibility = android.view.View.VISIBLE
            adapter.notifyDataSetChanged()
            return
        }
        Store.sortSessions()
        for (s in Store.sessions) {
            var headerAdded = false
            for ((i, m) in s.messages.withIndex()) {
                if (m.text.contains(q, ignoreCase = true)) {
                    if (!headerAdded) {
                        rows.add(Row.Header(s))
                        headerAdded = true
                    }
                    rows.add(Row.Hit(s, i, m))
                }
            }
        }
        if (rows.isEmpty()) {
            b.tvSearchEmpty.text = "未找到包含“$q”的聊天记录"
            b.tvSearchEmpty.visibility = android.view.View.VISIBLE
        } else {
            b.tvSearchEmpty.visibility = android.view.View.GONE
        }
        adapter.notifyDataSetChanged()
    }

    /** 命中摘要：换行转空格、截取关键词附近 120 字，关键词高亮加粗。 */
    private fun buildSnippet(text: String, q: String): CharSequence {
        val flat = text.replace('\n', ' ').replace('\r', ' ')
        val idx = flat.indexOf(q, ignoreCase = true)
        val start = maxOf(0, idx - 30)
        val end = minOf(flat.length, start + 120)
        var piece = flat.substring(start, end)
        if (start > 0) piece = "…$piece"
        if (end < flat.length) piece = "$piece…"

        val span = SpannableString(piece)
        val color = ContextCompat.getColor(this, R.color.primary)
        var from = 0
        while (true) {
            val hit = piece.indexOf(q, from, ignoreCase = true)
            if (hit < 0) break
            span.setSpan(ForegroundColorSpan(color), hit, hit + q.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            span.setSpan(StyleSpan(Typeface.BOLD), hit, hit + q.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            from = hit + q.length
        }
        return span
    }

    // ---- 结果列表 ----

    private inner class ResultAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        inner class HeaderHolder(val binding: ItemSearchHeaderBinding) : RecyclerView.ViewHolder(binding.root)
        inner class HitHolder(val binding: ItemSearchHitBinding) : RecyclerView.ViewHolder(binding.root)

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = if (rows[position] is Row.Header) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == 0) HeaderHolder(ItemSearchHeaderBinding.inflate(inflater, parent, false))
            else HitHolder(ItemSearchHitBinding.inflate(inflater, parent, false))
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Header -> holder as HeaderHolder
                is Row.Hit -> holder as HitHolder
            }
            when (holder) {
                is HeaderHolder -> {
                    val s = (rows[position] as Row.Header).session
                    holder.binding.tvHeader.text = "💬 ${s.displayTitle()}"
                }
                is HitHolder -> {
                    val hit = rows[position] as Row.Hit
                    holder.binding.tvSnippet.text = buildSnippet(hit.msg.text, query)
                    val who = if (hit.msg.role == com.example.myai.data.MsgRole.User) "我" else "AI"
                    holder.binding.tvHitTime.text = "$who · ${Format.relativeTime(hit.msg.time)}"
                    holder.binding.root.setOnClickListener {
                        setResult(RESULT_OK, Intent()
                            .putExtra("sessionId", hit.session.id)
                            .putExtra("msgIndex", hit.msgIndex))
                        finish()
                    }
                }
            }
        }
    }
}