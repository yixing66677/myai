package com.example.myai

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.myai.data.BrowserHistoryStore
import com.example.myai.data.Store
import com.example.myai.databinding.ActivityBrowserHistoryBinding
import com.example.myai.databinding.ItemBrowserHistoryBinding
import com.example.myai.ui.SwipeRevealLayout
import com.example.myai.util.Format

/**
 * 内置浏览器浏览历史列表。
 * 点击条目把 URL 回传给 [BrowserActivity] 继续在当前浏览器打开；
 * 左滑露出删除；长按进入多选后可单选/全选/批量删除；按返回先退出多选，再退出页面。
 */
class BrowserHistoryActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_URL = "open_url"
    }

    private lateinit var b: ActivityBrowserHistoryBinding
    private lateinit var adapter: HistoryAdapter
    private var items: List<BrowserHistoryStore.Item> = emptyList()
    private val selected = LinkedHashSet<String>()
    private var selectionMode = false
    private var openedRow: SwipeRevealLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        com.example.myai.util.ThemeHelper.apply()
        enableEdgeToEdge()
        b = ActivityBrowserHistoryBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.browserHistoryRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        adapter = HistoryAdapter()
        b.rvHistory.layoutManager = LinearLayoutManager(this)
        b.rvHistory.adapter = adapter

        b.btnBack.setOnClickListener { handleBack() }
        b.btnSelectAll.setOnClickListener { toggleSelectAll() }
        b.btnDeleteSelected.setOnClickListener { confirmDeleteSelected() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBack()
            }
        })

        refresh()
    }

    private fun handleBack() {
        if (selectionMode) {
            exitSelectionMode()
        } else {
            finish()
        }
    }

    private fun exitSelectionMode() {
        selectionMode = false
        selected.clear()
        closeOpenRow()
        adapter.notifyDataSetChanged()
        updateHeader()
    }

    private fun closeOpenRow() {
        openedRow?.close()
        openedRow = null
    }

    private fun refresh() {
        items = BrowserHistoryStore.list(this)
        val urls = items.map { it.url }.toSet()
        selected.retainAll(urls)
        if (items.isEmpty() || (selectionMode && selected.isEmpty())) selectionMode = false
        if (!selectionMode) selected.clear()
        adapter.notifyDataSetChanged()
        val empty = items.isEmpty()
        b.tvEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        b.rvHistory.visibility = if (empty) View.GONE else View.VISIBLE
        b.tvTip.visibility = if (empty) View.GONE else View.VISIBLE
        updateHeader()
    }

    private fun updateHeader() {
        b.tvTitle.text = if (selectionMode) "已选 ${selected.size} 项" else "浏览历史"
        b.btnSelectAll.visibility = if (selectionMode) View.VISIBLE else View.GONE
        b.btnDeleteSelected.visibility = if (selectionMode) View.VISIBLE else View.GONE
        val allSelected = items.isNotEmpty() && selected.size == items.size
        b.btnSelectAll.text = if (allSelected) "取消全选" else "全选"
        b.btnDeleteSelected.text = "删除(${selected.size})"
        b.btnDeleteSelected.isEnabled = selected.isNotEmpty()
    }

    private fun toggleSelectAll() {
        if (!selectionMode) return
        if (items.isNotEmpty() && selected.size == items.size) {
            exitSelectionMode()
            return
        }
        selected.clear()
        selected.addAll(items.map { it.url })
        closeOpenRow()
        adapter.notifyDataSetChanged()
        updateHeader()
    }

    private fun toggleSelect(item: BrowserHistoryStore.Item) {
        if (!selectionMode) {
            selectionMode = true
            selected.clear()
            selected.add(item.url)
        } else if (!selected.add(item.url)) {
            selected.remove(item.url)
        }
        if (selected.isEmpty()) {
            selectionMode = false
        }
        closeOpenRow()
        adapter.notifyDataSetChanged()
        updateHeader()
    }

    private fun openItem(item: BrowserHistoryStore.Item) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_OPEN_URL, item.url))
        finish()
    }

    private fun confirmDeleteOne(item: BrowserHistoryStore.Item) {
        closeOpenRow()
        AlertDialog.Builder(this)
            .setTitle("删除浏览历史")
            .setMessage("确定删除这条浏览历史？")
            .setPositiveButton("删除") { _, _ ->
                BrowserHistoryStore.remove(this, setOf(item.url))
                selected.remove(item.url)
                refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDeleteSelected() {
        if (selected.isEmpty()) return
        val urls = selected.toSet()
        val count = urls.size
        closeOpenRow()
        AlertDialog.Builder(this)
            .setTitle("删除浏览历史")
            .setMessage("确定删除所选的 $count 条浏览历史？")
            .setPositiveButton("删除") { _, _ ->
                BrowserHistoryStore.remove(this, urls)
                selected.clear()
                selectionMode = false
                refresh()
                Toast.makeText(this, "已删除 $count 条浏览历史", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    inner class HistoryAdapter : RecyclerView.Adapter<HistoryAdapter.Holder>() {

        inner class Holder(val binding: ItemBrowserHistoryBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemBrowserHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val root = holder.binding.root as SwipeRevealLayout
            root.close()
            if (openedRow === root) openedRow = null

            holder.binding.tvTitle.text = item.title.ifBlank { item.url }
            holder.binding.tvUrl.text = item.url
            holder.binding.tvTime.text = Format.relativeTime(item.time)

            val checked = item.url in selected
            holder.binding.tvCheck.visibility = if (selectionMode) View.VISIBLE else View.GONE
            if (selectionMode) {
                if (checked) {
                    holder.binding.tvCheck.setBackgroundResource(R.drawable.bg_kb_check)
                    holder.binding.tvCheck.text = "✓"
                    holder.binding.tvCheck.setTextColor(Color.WHITE)
                    holder.binding.tvCheck.textSize = 12f
                } else {
                    holder.binding.tvCheck.background = null
                    holder.binding.tvCheck.text = "○"
                    holder.binding.tvCheck.setTextColor(
                        ContextCompat.getColor(holder.binding.root.context, R.color.text_hint)
                    )
                    holder.binding.tvCheck.textSize = 14f
                }
            } else {
                holder.binding.tvCheck.background = null
                holder.binding.tvCheck.text = "○"
            }

            holder.binding.btnDelete.setOnClickListener { confirmDeleteOne(item) }

            holder.binding.itemContent.setOnClickListener {
                if (root.isOpened()) {
                    root.close()
                    return@setOnClickListener
                }
                if (selectionMode) toggleSelect(item) else openItem(item)
            }

            holder.binding.itemContent.setOnLongClickListener {
                if (!selectionMode) {
                    selectionMode = true
                    selected.clear()
                    selected.add(item.url)
                    closeOpenRow()
                    adapter.notifyDataSetChanged()
                    updateHeader()
                } else {
                    toggleSelect(item)
                }
                true
            }

            root.onOpenedListener = { who ->
                if (openedRow !== who) openedRow?.close()
                openedRow = who
            }
        }

        override fun onViewRecycled(holder: Holder) {
            val root = holder.binding.root as? SwipeRevealLayout
            root?.close()
            if (openedRow === root) openedRow = null
            super.onViewRecycled(holder)
        }
    }
}