package com.example.myai

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.myai.data.OwnedFileCleaner
import com.example.myai.data.Session
import com.example.myai.data.Store
import com.example.myai.memory.MemoryManager
import com.example.myai.databinding.ActivityArchiveBinding
import com.example.myai.databinding.ItemSessionBinding
import com.example.myai.util.Format

/**
 * 归档列表：条目是「整段会话」。点击回到主界面打开它（并自动解除归档，免得打开后又在列表里找不到），
 * 长按可取消归档或直接删除。与「收藏的会话」同一套交互，只是作用对象从单条气泡换成整段会话。
 */
class ArchiveActivity : AppCompatActivity() {

    private lateinit var b: ActivityArchiveBinding
    private lateinit var adapter: ArchiveAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        com.example.myai.util.ThemeHelper.apply()
        enableEdgeToEdge()
        b = ActivityArchiveBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.archiveRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        adapter = ArchiveAdapter()
        b.rvArchive.layoutManager = LinearLayoutManager(this)
        b.rvArchive.adapter = adapter
        refresh()
    }

    private fun refresh() {
        val list = Store.sessions.filter { it.archived }.sortedByDescending { it.updatedAt }
        adapter.setData(list)
        b.emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        b.rvArchive.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
    }

    inner class ArchiveAdapter : RecyclerView.Adapter<ArchiveAdapter.Holder>() {
        private val items = ArrayList<Session>()

        fun setData(list: List<Session>) {
            items.clear(); items.addAll(list); notifyDataSetChanged()
        }

        inner class Holder(val binding: ItemSessionBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemSessionBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val s = items[position]
            holder.binding.tvTitle.text = s.displayTitle()
            holder.binding.tvSessionTime.text = Format.relativeTime(s.updatedAt)
            holder.binding.ivPin.visibility = View.GONE
            holder.binding.sessionRoot.setBackgroundResource(android.R.color.transparent)
            holder.binding.sessionRoot.setOnClickListener {
                // 打开即解除归档：否则用户在主列表里翻不到刚看过的那条会话
                s.archived = false
                Store.saveSessions()
                setResult(RESULT_OK, Intent().putExtra("sessionId", s.id).putExtra("msgIndex", -1))
                finish()
            }
            holder.binding.sessionRoot.setOnLongClickListener {
                AlertDialog.Builder(this@ArchiveActivity)
                    .setTitle(s.displayTitle())
                    .setItems(arrayOf("取消归档", "删除会话")) { _, which ->
                        when (which) {
                            0 -> {
                                s.archived = false
                                Store.saveSessions()
                                refresh()
                            }
                            1 -> AlertDialog.Builder(this@ArchiveActivity)
                                .setTitle("删除任务")
                                .setMessage("确定删除“${s.displayTitle()}”及其全部聊天记录吗？")
                                .setPositiveButton("删除") { _, _ ->
                                    OwnedFileCleaner.release(this@ArchiveActivity, s.messages.toList(), s.id)
                                    Store.sessions.remove(s)
                                    MemoryManager.deleteSessionMemory(this@ArchiveActivity, s.id)
                                    Store.saveSessions()
                                    refresh()
                                }
                                .setNegativeButton("取消", null)
                                .show()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
                true
            }
        }
    }
}