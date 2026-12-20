package com.example.myai.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.example.myai.data.KnowledgeStore
import com.example.myai.databinding.ItemKnowledgeBinding

/**
 * 知识库列表：整行点击＝启用/取消（绿勾表示本会话已勾选），右侧「查看」进编辑；
 * 左滑只把行内容推开、露出右侧红色「删除」按钮，点按钮才由 Activity 弹二次确认，
 * 取消时把该行刷回原位。
 */
class KnowledgeAdapter(
    private val items: MutableList<KnowledgeStore.Item>,
    private val selected: MutableSet<String>,
    private val callbacks: Callbacks
) : RecyclerView.Adapter<KnowledgeAdapter.VH>() {

    interface Callbacks {
        fun onToggle(item: KnowledgeStore.Item)
        fun onView(item: KnowledgeStore.Item)
        fun onAskDelete(item: KnowledgeStore.Item, position: Int, restore: () -> Unit)
    }

    class VH(val b: ItemKnowledgeBinding) : RecyclerView.ViewHolder(b.root)

    private var openName: String? = null
    private var deleteWidthPx = 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val vh = VH(ItemKnowledgeBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        deleteWidthPx = (84 * vh.itemView.resources.displayMetrics.density).toInt()
        return vh
    }

    /** 供 ItemTouchHelper 把滑动距离限制在删除按钮宽度内。 */
    fun deleteWidth(): Int = deleteWidthPx

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val open = item.name == openName
        holder.b.tvName.text = item.name
        holder.b.tvMeta.text = "${item.chars} 字"
        holder.b.tvCheck.visibility = if (item.name in selected) View.VISIBLE else View.INVISIBLE
        holder.b.rowContent.translationX = if (open) -deleteWidthPx.toFloat() else 0f
        holder.b.rowContent.setOnClickListener {
            if (open) closeOpen() else callbacks.onToggle(item)
        }
        holder.b.btnView.setOnClickListener { callbacks.onView(item) }
        holder.b.btnDelete.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
            callbacks.onAskDelete(item, pos) { closeOpen() }
        }
    }

    /** 左滑到位后：记录当前展开的这一行并刷回原位动画，删除按钮露在右侧。 */
    fun openAt(position: Int) {
        if (position !in items.indices) return
        if (openName == items[position].name) return
        openName = items[position].name
        notifyDataSetChanged()
    }

    /** 这一行当前是否已展开删除按钮（供滑动方向与回弹偏移判断）。 */
    fun isOpenAt(position: Int): Boolean =
        position in items.indices && items[position].name == openName

    /** 收起已展开的删除按钮。 */
    fun closeOpen() {
        if (openName == null) return
        openName = null
        notifyDataSetChanged()
    }

    fun remove(position: Int) {
        if (position !in items.indices) return
        openName = null
        items.removeAt(position)
        notifyItemRemoved(position)
    }

    fun replaceAll(list: List<KnowledgeStore.Item>) {
        openName = null
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun markSelected(name: String, on: Boolean) {
        if (on) selected.add(name) else selected.remove(name)
        notifyDataSetChanged()
    }
}
