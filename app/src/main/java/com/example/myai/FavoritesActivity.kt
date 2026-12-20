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
import com.example.myai.data.Session
import com.example.myai.data.SessionMessage
import com.example.myai.data.Store
import com.example.myai.databinding.ActivityFavoritesBinding
import com.example.myai.databinding.ItemSessionBinding
import com.example.myai.util.Format

/**
 * 收藏列表：条目是「单条被收藏的气泡」（不是整段会话）。点击打开其所在会话并定位到那一条，
 * 长按取消该条收藏并即时刷新。数据直接读写 Store 里对应的 SessionMessage，取消后持久化。
 */
class FavoritesActivity : AppCompatActivity() {

    private lateinit var b: ActivityFavoritesBinding
    private lateinit var adapter: FavAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        com.example.myai.util.ThemeHelper.apply()
        enableEdgeToEdge()
        b = ActivityFavoritesBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.favRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        adapter = FavAdapter()
        b.rvFavorites.layoutManager = LinearLayoutManager(this)
        b.rvFavorites.adapter = adapter
        refresh()
    }

    private fun refresh() {
        val favs = ArrayList<FavRef>()
        for (s in Store.sessions) {
            for (i in s.messages.indices) {
                val m = s.messages[i]
                if (m.favorited) favs.add(FavRef(s, i, m))
            }
        }
        favs.sortByDescending { it.msg.time }
        adapter.setData(favs)
        b.emptyView.visibility = if (favs.isEmpty()) View.VISIBLE else View.GONE
        b.rvFavorites.visibility = if (favs.isEmpty()) View.GONE else View.VISIBLE
    }

    /** 收藏条目的预览文本：去掉代码块与 markdown 修饰符、压成一行、截断。 */
    private fun preview(m: SessionMessage): String {
        val raw = m.text
            .replace(Regex("```[\\s\\S]*?```"), "（代码）")
            .replace(Regex("[#*_>`]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        return when {
            raw.isEmpty() -> "（空）"
            raw.length > 60 -> raw.take(60) + "…"
            else -> raw
        }
    }

    data class FavRef(val session: Session, val index: Int, val msg: SessionMessage)

    inner class FavAdapter : RecyclerView.Adapter<FavAdapter.Holder>() {
        private val items = ArrayList<FavRef>()

        fun setData(list: List<FavRef>) {
            items.clear(); items.addAll(list); notifyDataSetChanged()
        }

        inner class Holder(val binding: ItemSessionBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemSessionBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val r = items[position]
            holder.binding.tvTitle.text = preview(r.msg)
            holder.binding.tvSessionTime.text = "《${r.session.displayTitle()}》 · ${Format.relativeTime(r.msg.time)}"
            holder.binding.ivPin.visibility = View.GONE
            holder.binding.sessionRoot.setOnClickListener {
                val result = Intent().putExtra("sessionId", r.session.id).putExtra("msgIndex", r.index)
                setResult(RESULT_OK, result)
                finish()
            }
            holder.binding.sessionRoot.setOnLongClickListener {
                AlertDialog.Builder(this@FavoritesActivity)
                    .setTitle("取消收藏")
                    .setMessage("把这一条从收藏中移除？")
                    .setPositiveButton("取消收藏") { _, _ ->
                        r.msg.favorited = false
                        Store.saveSessions()
                        refresh()
                    }
                    .setNegativeButton("保留", null)
                    .show()
                true
            }
        }
    }
}
