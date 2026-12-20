package com.example.myai.ui

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.view.Window
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.widget.ScrollView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.example.myai.R
import com.example.myai.ArtifactDiffActivity
import com.example.myai.ArtifactViewActivity
import com.example.myai.data.Attachment
import com.example.myai.data.MsgRole
import com.example.myai.data.ResponseBlock
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.widget.LinearLayout
import android.widget.TextView
import com.example.myai.databinding.ItemChatAssistantBinding
import com.example.myai.databinding.ItemChatNoteBinding
import com.example.myai.databinding.ItemChatUserBinding
import com.example.myai.databinding.ViewCodeBlockBinding
import com.example.myai.util.Format
import com.example.myai.ui.ImageViewer
import android.graphics.drawable.GradientDrawable
import org.json.JSONObject
import java.io.File

/** 聊天列表中的一条（role=null 表示居中系统提示；ctxIndex 对应发送上下文索引）。 */
data class ChatItem(
    val role: MsgRole?,
    var text: String = "",
    var reasoning: String = "",
    var time: Long = System.currentTimeMillis(),
    var attachments: List<Attachment> = emptyList(),
    var streaming: Boolean = false,
    var expanded: Boolean = false,
    var bubbleExpanded: Boolean = false,
    var isError: Boolean = false,
    var flash: Boolean = false,
    var favorited: Boolean = false,
    var display: String? = null,
    var ctxIndex: Int = -1,
    var blocks: List<ResponseBlock> = emptyList(),
    // 仅由 UI 线程维护；不修改可能由流式线程复制/替换的 ResponseBlock。
    val expandedBlockIds: MutableSet<String> = mutableSetOf()
)

/**
 * 聊天适配器（对应 PC 版 ChatBubble）：
 *   用户右侧蓝色气泡（含图片缩略图/文档名）、AI 左侧白色气泡（深度思考可折叠 + Markdown + 代码块）、
 *   系统提示居中浅灰；底部动作：复制 / 重输(用户) / 删除。
 */
class ChatAdapter(private val callbacks: Callbacks) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    interface Callbacks {
        fun onCopy(item: ChatItem)
        fun onRegen(item: ChatItem)
        fun onDelete(item: ChatItem)
        fun onSpeak(item: ChatItem)
        fun onToggleReasoning(item: ChatItem)
        fun onCopyCode(code: String)
        fun onBubbleLongPress(item: ChatItem, anchor: View) {}
        /** 代码块长按：在 (rawX,rawY) 处对 [tv] 拉起自绘文字选择浮层。 */
        fun onCodeSelect(tv: TextView, rawX: Int, rawY: Int) {}
        /** 选择浮层「引用」：把选中文本写回输入框。 */
        fun onQuoteText(text: String) {}
        // 纯文本“AI 修改后写回”：这条回复是否真的在跟文件打交道（本轮动过产物 / 提问带了文本附件）
        fun canApplyToFile(item: ChatItem): Boolean = false
        fun onApplyToFile(item: ChatItem) {}
        /** 点开附件正文：查看/编辑浏览器或文档实际发给模型的内容。 */
        fun onOpenAttachmentText(item: ChatItem, att: Attachment) {}
        /** 点开文档附件的逐页图预览（docx/doc/pdf 等转出来的页图）。 */
        fun onOpenAttachmentPages(item: ChatItem, att: Attachment) {}
        /** 点击 AI 气泡里的蓝色链接：在内置浏览器打开该网址。 */
        fun onOpenUrl(url: String) {}
    }

    val items = mutableListOf<ChatItem>()

    /** 旧版（无 blocks）思考正文的命中哨兵：双击它 = 点「🧠 深度思考」那行的三角形。 */
    private val LEGACY_REASONING = "legacy-reasoning"

    /** 正在朗读的气泡（三态：朗读→2倍速→停止，由 MainActivity 维护），bind 据此显示按钮文案。 */
    @Volatile var speakingItem: ChatItem? = null
    @Volatile var speakingTwoX: Boolean = false
    /** 当前朗读是否为流式（正文还在增长）：是则按钮只有「停止」一态。 */
    @Volatile var speakingStreaming: Boolean = false

    /** 正在生成的那条气泡：它的朗读键在出现第一个断句标点后即可点击（其余动作仍禁用）。 */
    @Volatile var streamingItem: ChatItem? = null

    /** 生成过程中禁用气泡动作按钮，避免与流式回写竞态。 */
    var busy = false

    private val thumbCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8)
            .coerceIn(2L * 1024 * 1024, 16L * 1024 * 1024)
            .toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** 系统内存紧张时由 MainActivity 回调清空缩略图缓存；下次滑回时再按需解码。 */
    fun clearThumbCache() = thumbCache.evictAll()

    /** 朗读按钮文案：非当前气泡=「朗读」；流式中=「停止」；1 倍速=「2倍速」；2 倍速=「停止」。 */
    private fun speakLabel(item: ChatItem): Int =
        if (item !== speakingItem) R.string.speak
        else if (speakingStreaming) R.string.stop_speak
        else if (!speakingTwoX) R.string.speak_2x
        else R.string.stop_speak

    /** 正文里是否已有「可朗读」的断句标点。代码块里的标点不算——那段会被跳过不读。 */
    private fun hasBreak(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val hit = when (c) {
                '。', '！', '？', '；', '，', '、', '\n', '!', '?', ';', ',' -> true
                '.' -> {
                    val n = if (i + 1 < text.length) text[i + 1] else ' '
                    n == ' ' || n == '\n' || n == '\r'
                }
                else -> false
            }
            if (hit && !com.example.myai.util.TtsChunker.inCodeBlock(text, i)) return true
            i++
        }
        return false
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int {
        val item = items[position]
        return when {
            item.role == null -> 2
            item.role == MsgRole.User -> 0
            else -> 1
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            0 -> UserHolder(ItemChatUserBinding.inflate(inflater, parent, false))
            1 -> AssistantHolder(ItemChatAssistantBinding.inflate(inflater, parent, false))
            else -> NoteHolder(ItemChatNoteBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val item = items[position]
        when (holder) {
            is UserHolder -> holder.bind(item)
            is AssistantHolder -> holder.bind(item)
            is NoteHolder -> holder.binding.tvNote.text = item.text
        }
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        stopMedia(holder.itemView)
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        stopMedia(holder.itemView)
        super.onViewRecycled(holder)
    }

    private fun stopMedia(view: View) {
        if (view is MediaView) view.stop()
        else if (view is ViewGroup) {
            for (i in 0 until view.childCount) stopMedia(view.getChildAt(i))
        }
    }

    fun submit(list: List<ChatItem>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    // ---- 用户气泡 ----

    inner class UserHolder(val binding: ItemChatUserBinding) : RecyclerView.ViewHolder(binding.root) {
        private var boundItem: ChatItem? = null
        private val videos = mutableMapOf<String, MediaView>()
        private var bubbleToggleListener: View.OnClickListener? = null

        fun bind(item: ChatItem) {
            if (boundItem !== item) {
                stopMedia(binding.llMedia)
                binding.llMedia.removeAllViews()
                videos.clear()
                boundItem = item
            }
            binding.tvTime.text = "我 · ${Format.fullTime(item.time)}"
            binding.tvText.text = (item.display ?: item.text).ifEmpty { "(附件)" }
            // 短消息贴合内容、长消息到上限换行：用 wrap_content + maxWidth，避免 match_parent 在 wrap 测量下塌成一列。
            binding.tvText.maxWidth = (binding.root.resources.displayMetrics.widthPixels * 0.78f).toInt()
            // 关掉 XML 里的原生可选（系统紫色选择、且无法点外部取消），改用与 AI 气泡一致的自绘选区浮层。
            binding.tvText.setTextIsSelectable(false)
            binding.bubble.setBackgroundResource(if (item.flash) R.drawable.bg_flash else R.drawable.bg_bubble_user)

            applyUserCollapse(item)

            // 图片缩略图（全部图片附件都渲染；旧版只画第一张，多图时其余只剩正文 [图片:] 标记）
            // ——放在气泡下方的独立容器 llMedia，不再作为 tvText 的兄弟挤占其高度，避免长文本被压缩成内部滚动导致“显示不全”
            for (i in binding.llMedia.childCount - 1 downTo 0) {
                if (binding.llMedia.getChildAt(i) !is MediaView) binding.llMedia.removeViewAt(i)
            }
            var mediaImgs = item.attachments.filter { it.isImage }
            var imgSlot = 0
            for (att in mediaImgs) {
                val bmp = loadThumb(att) ?: continue
                val density = binding.root.context.resources.displayMetrics.density
                val iv = android.widget.ImageView(binding.root.context)
                iv.layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                )
                iv.adjustViewBounds = true
                iv.maxWidth = (220 * density).toInt()
                iv.maxHeight = (220 * density).toInt()
                iv.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                iv.contentDescription = "图片附件，点击查看大图"
                iv.setImageBitmap(bmp)
                iv.isClickable = true
                val target = att
                iv.setOnClickListener { ImageViewer.show(binding.root.context, listOf(target), 0, target.fileName) }
                binding.llMedia.addView(iv, imgSlot)
                imgSlot++
            }
            val videoAttachments = item.attachments.withIndex()
                .filter { it.value.mediaType?.startsWith("video/") == true }
            val videoKeys = videoAttachments.mapTo(mutableSetOf()) { "${it.index}:${it.value.sourcePath}" }
            val iterator = videos.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key !in videoKeys) {
                    entry.value.stop()
                    binding.llMedia.removeView(entry.value)
                    iterator.remove()
                }
            }
            videoAttachments.forEach { (index, att) ->
                val view = videos.getOrPut("$index:${att.sourcePath}") {
                    MediaView(binding.root.context).also { binding.llMedia.addView(it) }
                }
                view.bind(att)
            }
            binding.llMedia.visibility = if (binding.llMedia.childCount > 0) View.VISIBLE else View.GONE

            // 文档附件名列表（图片有缩略图、视频有播放器，均不再重复成 📄 文字行）
            binding.llDocs.removeAllViews()
            val docs = item.attachments.filter { !it.isImage && !it.isAudio && it.mediaType?.startsWith("video/") != true }
            binding.llDocs.visibility = if (docs.isEmpty()) View.GONE else View.VISIBLE
            // 固定可用宽度，让长附件名换行显示而非被气泡裁切（wrap_content 父容器不会自动重排子 View）。
            val docMaxW = (binding.root.resources.displayMetrics.widthPixels * 0.72f).toInt()
            for (att in docs) {
                val tv = android.widget.TextView(binding.root.context)
                // 文档不再在气泡下面铺长图/首图：条目本身可点，点开进逐页预览（文字附件则看发给模型的正文）
                val hasPages = att.pageImages.isNotEmpty()
                val hasInline = att.inlineImages.isNotEmpty()
                // 长期记忆附件的正文只在 .md 里，JSON 里没有，所以可点性看 charCount
                val openable = hasPages || hasInline ||
                    (!att.isImage && (!att.extractedText.isNullOrEmpty() || att.charCount > 0))
                tv.text = when {
                    // 引用附件：气泡里显示成「❝ 引用·…（N 字）· 点击查看」，与 📄 文件区分开
                    att.fileName.startsWith("引用·") ->
                        "❝ ${att.fileName}（${att.extractedText?.length ?: 0} 字）" + if (openable) "· 点击查看" else ""
                    // 上下文附件：整轮问答压成的一条，标注字数和随行图片数
                    att.fileName.startsWith("上下文·") ->
                        "🧩 ${att.fileName}（${att.extractedText?.length ?: 0} 字" +
                            (if (att.inlineImages.isNotEmpty()) "、${att.inlineImages.size} 张图" else "") + "）" +
                            if (openable) "· 点击查看" else ""
                    // 长期记忆附件：本轮临时挂上的一条召回结果，标出段数，点开可看发给模型的原文
                    // 正文只在 .md 里（不进会话 JSON），字数取 charCount
                    att.fileName.startsWith("长期记忆·") ->
                        "🧠 ${att.fileName}（${att.charCount} 字）" + if (openable) "· 点击查看" else ""
                    // 知识库附件：本会话勾选的资料，每轮都随消息带上
                    att.fileName.startsWith("知识库·") ->
                        "📚 ${att.fileName}（${att.charCount} 字）" + if (openable) "· 点击查看" else ""
                    hasPages -> "📄 ${att.fileName}（${att.pageImages.size} 页${if (hasInline) "、${att.inlineImages.size} 张图" else ""}）· 点击预览"
                    hasInline -> "📄 ${att.fileName}（含 ${att.inlineImages.size} 张图）· 点击预览"
                    else -> "📄 ${att.fileName}（${Format.formatSize(att.size)}）" + if (openable) "· 点击查看" else ""
                }
                tv.textSize = 12f
                tv.setTextColor(ContextCompat.getColor(binding.root.context, R.color.user_text))
                tv.alpha = 0.9f
                tv.setHorizontallyScrolling(false)
                tv.isSingleLine = false
                tv.maxWidth = docMaxW
                tv.layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                )
                if (openable) {
                    val outValue = android.util.TypedValue()
                    tv.context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                    tv.setBackgroundResource(outValue.resourceId)
                    tv.setOnClickListener {
                        if (hasPages || hasInline) callbacks.onOpenAttachmentPages(item, att)
                        else callbacks.onOpenAttachmentText(item, att)
                    }
                }
                binding.llDocs.addView(tv)
            }

            // 音频附件：单独一行「点击播放」，点开复用全屏播放器，和模型回音频的体验保持一致
            val audios = item.attachments.filter { it.isAudio && !it.sourcePath.isNullOrBlank() }
            binding.llDocs.visibility = if (docs.isEmpty() && audios.isEmpty()) View.GONE else View.VISIBLE
            for (att in audios) {
                val tv = android.widget.TextView(binding.root.context)
                tv.text = "🔊 ${att.fileName}（${Format.formatSize(att.size)}）· 点击播放"
                tv.textSize = 12f
                tv.setTextColor(ContextCompat.getColor(binding.root.context, R.color.user_text))
                tv.alpha = 0.9f
                tv.maxWidth = docMaxW
                tv.layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                )
                val outValue = android.util.TypedValue()
                tv.context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                tv.setBackgroundResource(outValue.resourceId)
                tv.setOnClickListener {
                    com.example.myai.PlayerActivity.open(
                        binding.root.context, att.sourcePath!!, att.fileName, att.mediaType
                    )
                }
                binding.llDocs.addView(tv)
            }

            // 用户气泡：生成中照旧不能删、不能重输（两者都会改列表/上下文，和流式回写打架），
            // 但复制和朗读只读已经发出去的文字，随时可用。
            binding.btnRegen.isEnabled = !busy
            binding.btnRegen.alpha = if (busy) 0.4f else 1f
            binding.btnDelete.isEnabled = !busy
            binding.btnDelete.alpha = if (busy) 0.4f else 1f
            binding.btnCopy.isEnabled = true
            binding.btnCopy.alpha = 1f
            binding.btnSpeak.isEnabled = true
            binding.btnSpeak.alpha = 1f
            binding.btnSpeak.setText(speakLabel(item))
            binding.btnRegen.setOnClickListener { callbacks.onRegen(item) }
            binding.btnCopy.setOnClickListener { callbacks.onCopy(item) }
            binding.btnDelete.setOnClickListener { callbacks.onDelete(item) }
            binding.btnSpeak.setOnClickListener { callbacks.onSpeak(item) }
            binding.bubble.setOnLongClickListener {
                callbacks.onBubbleLongPress(item, it)
                true
            }
        }

        /** 用户气泡按行数折叠：0=全部显示；N>0 未展开时把整块气泡精确截断到前 N 个整行并在行末画省略号，
         *  左上角三角展开/收起。不再用 tvText.maxLines（那会让 wrap 宽度塌成一列）。切换只就地改截断高度，不重绑。 */
        private fun applyUserCollapse(item: ChatItem) {
            val n = com.example.myai.data.Store.config.userBubbleLines
            val toggle = binding.tvUserCollapse
            binding.bubble.setEllipsizeColor(ContextCompat.getColor(binding.root.context, R.color.user_text))
            if (n <= 0) {
                binding.bubble.collapseLines = 0
                binding.bubble.expanded = false
                toggle.visibility = View.GONE
                toggle.setOnClickListener(null)
                bubbleToggleListener = null
                return
            }
            binding.bubble.collapseLines = n
            binding.bubble.expanded = item.bubbleExpanded
            toggle.text = if (item.bubbleExpanded) "▾" else "▸"
            if (item.bubbleExpanded) {
                toggle.visibility = View.VISIBLE
            } else {
                // 未展开：箭头显隐交给测后的 clipped，不在每帧同步置 VISIBLE，避免逐帧闪现。
                toggle.post {
                    toggle.visibility = if (binding.bubble.clipped) View.VISIBLE else View.GONE
                }
            }
            val listener = bubbleToggleListener ?: View.OnClickListener {
                val it2 = boundItem ?: return@OnClickListener
                it2.bubbleExpanded = !it2.bubbleExpanded
                binding.bubble.expanded = it2.bubbleExpanded
                toggle.text = if (it2.bubbleExpanded) "▾" else "▸"
                if (!it2.bubbleExpanded) {
                    toggle.post { toggle.visibility = if (binding.bubble.clipped) View.VISIBLE else View.GONE }
                }
            }.also { bubbleToggleListener = it }
            toggle.setOnClickListener(listener)
        }
    }

    // ---- AI 气泡 ----

    /**
     * 能否当网页预览：模型标的语言是 html/htm，或正文（含没标语言的情况）本来就以 HTML 文档头开头。
     * 只看开头是为了把「片段级 html」也算进来——流式输出时语言标记可能还没落定。
     */
    private fun looksLikeHtml(lang: String, code: String): Boolean {
        val l = lang.trim().lowercase()
        if (l == "html" || l == "htm") return true
        val head = code.trimStart().take(160).lowercase()
        return head.startsWith("<!doctype html") || head.startsWith("<html")
    }

    private fun previewHtml(ctx: android.content.Context, code: String) {
        com.example.myai.BrowserActivity.preview(ctx, code)
    }

    inner class AssistantHolder(val binding: ItemChatAssistantBinding) : RecyclerView.ViewHolder(binding.root) {
        private var boundItem: ChatItem? = null
        private var showingBlocks = false
        private val blockViews = mutableMapOf<String, BlockView>()
        private var blockError: TextView? = null
        private var bubbleToggleListener: View.OnClickListener? = null
        private var lastRenderSig: String? = null

        fun bind(item: ChatItem) {
            binding.tvTime.text = "AI · ${Format.fullTime(item.time)}"
            binding.bubble.setBackgroundResource(if (item.flash) R.drawable.bg_flash else R.drawable.bg_bubble_ai)

            val useBlocks = item.blocks.isNotEmpty()
            if (boundItem !== item || showingBlocks != useBlocks) {
                stopMedia(binding.llContent)
                binding.llContent.removeAllViews()
                blockViews.clear()
                blockError = null
                boundItem = item
                showingBlocks = useBlocks
            }
            if (useBlocks) {
                binding.tvReasonHeader.visibility = View.GONE
                binding.tvReasonHeader.setOnClickListener(null)
                binding.reasoningContainer.visibility = View.GONE
                renderBlocks(item)
            } else {
                bindLegacyContent(item)
            }

            // 复制：只读正文。生成中允许复制其它已经写完的气泡，正在被流式改写的那条不给（正文还在变）；
            // 删除会动列表和上下文，生成中一律禁用。
            val canCopy = !busy || (item !== streamingItem && !item.streaming)
            binding.btnCopy.isEnabled = canCopy
            binding.btnCopy.alpha = if (canCopy) 1f else 0.4f
            binding.btnDelete.isEnabled = !busy
            binding.btnDelete.alpha = if (busy) 0.4f else 1f
            // 朗读：生成中其它已写完的 AI 气泡照常可读；只有正在输出的那条要等第一个断句标点出现（打字慢时先灰着）
            val canSpeak = !busy || item !== streamingItem || hasBreak(item.text)
            binding.btnSpeak.isEnabled = canSpeak
            binding.btnSpeak.alpha = if (canSpeak) 1f else 0.4f
            binding.btnSpeak.setText(speakLabel(item))
            binding.btnCopy.setOnClickListener { callbacks.onCopy(item) }
            binding.btnDelete.setOnClickListener { callbacks.onDelete(item) }
            binding.btnSpeak.setOnClickListener { callbacks.onSpeak(item) }

            // 「写回原文件」：只在本条回复真的在跟文件打交道时才出现（本轮动过产物，或触发它的提问带了文本附件）。
            // 以前是按「会话里存在可写回附件」一刀切，结果聊到哪儿每条回复底下都挂一个，全是噪音。
            val canApply = !busy && !item.streaming && !item.isError && item.text.isNotEmpty() &&
                callbacks.canApplyToFile(item)
            binding.btnApply.visibility = if (canApply) View.VISIBLE else View.GONE
            binding.btnApply.setOnClickListener { callbacks.onApplyToFile(item) }

            val canRegen = !busy && !item.streaming && !item.isError
            binding.btnRegen.isEnabled = canRegen
            binding.btnRegen.alpha = if (canRegen) 1f else 0.4f
            binding.btnRegen.visibility = if (canRegen) View.VISIBLE else View.GONE
            binding.btnRegen.setOnClickListener { callbacks.onRegen(item) }

            binding.bubble.setOnLongClickListener {
                callbacks.onBubbleLongPress(item, it)
                true
            }
            bindLinkTap()

            applyAiCollapse(item)
        }

        /** AI 气泡按行数折叠：0=全部显示；N>0 未展开时把整块气泡精确截断到前 N 个整行并在行末画省略号，
         *  左上角三角展开/收起。截断依据子 TextView 真实 Layout，绝不切半行；子 View 仍按完整高度测量，正文 Layout
         *  保持全文，文字选择不受影响；非文本块（代码/媒体/工具）按主字号折算成整行。
         *  生成中默认不折叠（避免底部抖动与思考阶段空截断），可在设置里改为生成中也折叠。切换只就地改截断高度，不重绑。 */
        private fun applyAiCollapse(item: ChatItem) {
            val n = com.example.myai.data.Store.config.aiBubbleLines
            val toggle = binding.tvAiCollapse
            binding.bubble.setEllipsizeColor(ContextCompat.getColor(binding.root.context, R.color.ai_text))
            val collapseNow = n > 0 && (!item.streaming || !com.example.myai.data.Store.config.aiCollapseWhenDone)
            if (!collapseNow) {
                binding.bubble.collapseLines = 0
                binding.bubble.expanded = false
                toggle.visibility = View.GONE
                toggle.setOnClickListener(null)
                bubbleToggleListener = null
                return
            }
            binding.bubble.collapseLines = n
            binding.bubble.expanded = item.bubbleExpanded
            toggle.text = if (item.bubbleExpanded) "▾" else "▸"
            if (item.bubbleExpanded) {
                toggle.visibility = View.VISIBLE
            } else {
                // 未展开：箭头显隐交给测后的 clipped，不在每帧同步置 VISIBLE，避免逐帧闪现。
                toggle.post {
                    toggle.visibility = if (binding.bubble.clipped) View.VISIBLE else View.GONE
                }
            }
            val listener = bubbleToggleListener ?: View.OnClickListener {
                val it2 = boundItem ?: return@OnClickListener
                it2.bubbleExpanded = !it2.bubbleExpanded
                binding.bubble.expanded = it2.bubbleExpanded
                toggle.text = if (it2.bubbleExpanded) "▾" else "▸"
                if (!it2.bubbleExpanded) {
                    toggle.post { toggle.visibility = if (binding.bubble.clipped) View.VISIBLE else View.GONE }
                }
            }.also { bubbleToggleListener = it }
            toggle.setOnClickListener(listener)
        }

        private fun bindLegacyContent(item: ChatItem) {
            val hasReasoning = item.reasoning.isNotEmpty()
            val headerPresent = hasReasoning || (item.streaming && item.text.isEmpty())
            binding.tvReasonHeader.visibility = if (headerPresent) View.VISIBLE else View.GONE
            binding.tvReasonHeader.text = when {
                item.streaming && !hasReasoning -> "⏳ 正在思考…"
                item.expanded -> "🧠 深度思考 ▾"
                else -> "🧠 深度思考 ▸"
            }
            binding.tvReasonHeader.setOnClickListener {
                if (hasReasoning) {
                    item.expanded = !item.expanded
                    callbacks.onToggleReasoning(item)
                }
            }
            val showReasoning = hasReasoning && item.expanded
            binding.reasoningContainer.visibility = if (showReasoning) View.VISIBLE else View.GONE
            binding.tvReasoning.tag = LEGACY_REASONING
            if (showReasoning) binding.tvReasoning.text = item.reasoning

            binding.llContent.removeAllViews()
            when {
                item.isError -> binding.llContent.addView(errorView(item.text))
                item.text.isEmpty() && item.streaming && !hasReasoning -> {
                    binding.llContent.addView(recordTextView().apply { text = "⏳ 正在思考…" })
                }
                else -> renderMarkdown(binding.llContent, item.text, { item.text }, { item.streaming })
            }
        }

        // 仅增删/移动发生变化的块；状态更新不拆掉已有工具行。
        private fun renderBlocks(item: ChatItem) {
            val ids = item.blocks.mapTo(mutableSetOf()) { it.id }
            val iterator = blockViews.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key !in ids) {
                    stopMedia(entry.value.root)
                    binding.llContent.removeView(entry.value.root)
                    iterator.remove()
                }
            }
            item.blocks.forEachIndexed { index, block ->
                val view = blockViews.getOrPut(block.id) { BlockView() }
                if (binding.llContent.indexOfChild(view.root) != index) {
                    binding.llContent.removeView(view.root)
                    binding.llContent.addView(view.root, index)
                }
                view.bind(item, block)
            }
            // 错误是追加记录，不能替换已经收到的正文、思考和工具结果。
            if (item.isError) {
                val error = blockError ?: errorView(item.text).also { blockError = it }
                if (error.text.toString() != item.text) error.text = item.text
                if (error.parent == null) binding.llContent.addView(error)
            } else {
                blockError?.let { binding.llContent.removeView(it) }
                blockError = null
            }
        }

        private inner class BlockView {
            val root = LinearLayout(binding.root.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            private val body = LinearLayout(binding.root.context).apply {
                orientation = LinearLayout.VERTICAL
            }
            private val header = recordTextView().apply { setPadding(0, dp(4), 0, dp(4)) }
            private val preview = recordTextView().apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                alpha = 0.8f
            }
            private val details = recordTextView().apply { setTextIsSelectable(false) }
            /** 对话产物专用：一行「查看改动（−红 +绿）」/「查看文件」，点开进对比页或正文页。 */
            private val action = recordTextView().apply {
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.action_color))
                setPadding(0, dp(6), 0, dp(2))
                visibility = View.GONE
            }
            private val record = LinearLayout(binding.root.context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(View(context).apply {
                    setBackgroundColor(ContextCompat.getColor(context, R.color.reason_header))
                    alpha = 0.3f
                }, LinearLayout.LayoutParams(dp(2), ViewGroup.LayoutParams.MATCH_PARENT))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), 0, 0, dp(4))
                    addView(header)
                    addView(preview)
                    addView(details)
                    addView(action)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            private var renderedText: String? = null
            private var lastCodeLines = -1
            private var mediaView: MediaView? = null
            private var extrasBox: LinearLayout? = null

            init {
                root.addView(body)
                root.addView(record)
            }

            /** 工具行标题后的产物摘要：哪个文件、改了几行，收起状态下也能一眼看完。 */
            private fun artifactExtra(block: ResponseBlock): String {
                if (!block.name.startsWith("artifact_")) return ""
                val o = runCatching { JSONObject(block.result) }.getOrNull() ?: return ""
                o.optString("error").takeIf { it.isNotBlank() }?.let { return "（$it）" }
                return when (block.name) {
                    "artifact_edit" -> " · ${o.optString("name")} +${o.optInt("add")} −${o.optInt("del")}"
                    "artifact_save" -> " · ${o.optString("name")}（${o.optInt("lines")} 行）"
                    "artifact_read" -> " · ${o.optString("name")} 第 ${o.optInt("from")}–${o.optInt("to")} 行"
                    "artifact_list" -> " · ${o.optInt("count")} 个"
                    else -> ""
                }
            }

            fun bind(item: ChatItem, block: ResponseBlock) {
                val media = block.media.takeIf { block.status == "completed" }
                if (media != null) {
                    val view = mediaView ?: MediaView(root.context).also {
                        mediaView = it
                        root.addView(it)
                    }
                    view.visibility = View.VISIBLE
                    view.bind(media)
                } else {
                    mediaView?.apply { stop(); visibility = View.GONE }
                }
                // 附加媒体（第二张以后的图片、MCP/TTS 返回的音频）
                // 必须是纵向列表：默认 HORIZONTAL 时每张都是 MATCH_PARENT 宽，
                // 第 3 张起会被挤出屏幕，用户只看到第一张，误以为“只生成了一张”。
                val box = extrasBox ?: LinearLayout(root.context).also {
                    extrasBox = it
                    it.orientation = LinearLayout.VERTICAL
                    it.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    root.addView(it)
                }
                box.removeAllViews()
                block.mediaExtras.forEach { e ->
                    val ev = MediaView(root.context)
                    box.addView(ev)
                    ev.bind(e)
                }
                box.visibility = if (block.mediaExtras.isEmpty()) View.GONE else View.VISIBLE
                val isRecord = block.kind == "reasoning" || block.kind == "tool"
                body.visibility = if (isRecord) View.GONE else View.VISIBLE
                record.visibility = if (isRecord) View.VISIBLE else View.GONE
                if (!isRecord) {
                    val curCodeLines = com.example.myai.data.Store.config.codeBlockLines
                    if (renderedText != block.text || lastCodeLines != curCodeLines) {
                        renderMarkdown(body, block.text,
                            { item.blocks.firstOrNull { it.id == block.id }?.text ?: "" },
                            { item.streaming })
                        renderedText = block.text
                        lastCodeLines = curCodeLines
                    }
                    return
                }
                val expanded = block.id in item.expandedBlockIds
                val title = if (block.kind == "reasoning") {
                    if (block.status == "running") "思考中" else "已思考"
                } else {
                    val status = when (block.status) {
                        "running" -> "调用中"
                        "completed" -> "调用完成"
                        "failed" -> "失败"
                        "disabled" -> "已禁用"
                        "cancelled" -> "已停止"
                        else -> block.status
                    }
                    val label = com.example.myai.net.Skills.labelFor(block.name)
                        ?: com.example.myai.net.Skills.all.firstOrNull { it.name == block.name }?.label
                        ?: if (block.name.startsWith("mcp_")) "MCP: ${block.name.removePrefix("mcp_").substringBefore('_')}"
                        else block.name.ifBlank { "工具" }
                    "$label · $status" + artifactExtra(block)
                }
                updateText(header, "${if (expanded) "▾" else "▸"} $title")
                preview.visibility = if (!expanded && block.kind == "reasoning" && block.text.isNotBlank())
                    View.VISIBLE else View.GONE
                if (preview.visibility == View.VISIBLE) {
                    updateText(preview, block.text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty())
                }
                details.visibility = if (expanded) View.VISIBLE else View.GONE
                // 打上块 id：双击内容区时靠它认出「双击的是哪一块」，只收起这一块
                preview.tag = block.id
                details.tag = block.id
                if (expanded) {
                    updateText(details, if (block.kind == "reasoning") block.text else buildString {
                        append("参数\n")
                        append(block.arguments.ifBlank { "（无）" })
                        append("\n\n结果\n")
                        append(block.result.ifBlank { if (block.status == "running") "等待结果…" else "（无）" })
                    })
                }
                // 对话产物：改动独立成行（标题带 +N/−M），这里给「点开看红删绿」和「查看文件」的入口。
                if (block.name.startsWith("artifact_")) {
                    val o = runCatching { org.json.JSONObject(block.result) }.getOrNull()
                    val editId = o?.optString("edit").orEmpty()
                    val artId = o?.optString("id").orEmpty()
                    val ok = block.status == "completed" && o?.optBoolean("ok", false) == true
                    when {
                        ok && editId.isNotBlank() -> {
                            action.visibility = View.VISIBLE
                            action.text = "查看改动（− 红 / + 绿）"
                            action.setOnClickListener {
                                root.context.startActivity(
                                    Intent(root.context, ArtifactDiffActivity::class.java).putExtra("edit", editId)
                                )
                            }
                        }
                        ok && artId.isNotBlank() && block.name != "artifact_list" -> {
                            action.visibility = View.VISIBLE
                            action.text = "查看文件"
                            action.setOnClickListener {
                                root.context.startActivity(
                                    Intent(root.context, ArtifactViewActivity::class.java).putExtra("id", artId)
                                )
                            }
                        }
                        else -> {
                            action.visibility = View.GONE
                            action.setOnClickListener(null)
                        }
                    }
                } else {
                    action.visibility = View.GONE
                    action.setOnClickListener(null)
                }
                header.setOnClickListener {
                    // 按 ID 从当前条目取最新快照，不捕获已被 copy 替换的块内容。
                    if (boundItem !== item) return@setOnClickListener
                    val current = item.blocks.firstOrNull { it.id == block.id } ?: return@setOnClickListener
                    if (!item.expandedBlockIds.add(current.id)) item.expandedBlockIds.remove(current.id)
                    bind(item, current)
                }
            }
        }

        private fun updateText(view: TextView, text: String) {
            if (view.text.toString() != text) view.text = text
        }

        private fun recordTextView() = TextView(binding.root.context).apply {
            textSize = 14f
            setTextColor(ContextCompat.getColor(context, R.color.reason_header))
        }

        private fun errorView(text: String) = TextView(binding.root.context).apply {
            this.text = text
            textSize = 15f
            setTextColor(ContextCompat.getColor(context, R.color.err_text))
            setTextIsSelectable(false)
        }

        // 历史正文和 text 块共用 Markdown/代码块与代码复制逻辑。
        // source/live 用于「查看完整内容」全屏窗口的流式刷新：块模式按 blockId 取最新快照，legacy 取 item.text。
        private fun renderMarkdown(
            container: LinearLayout,
            text: String,
            source: (() -> String)? = null,
            live: (() -> Boolean)? = null
        ) {
            val ctx = binding.root.context
            // 数学排版解析器：行内/独立公式都用正文字号、正文同色渲染成位图（浅/深主题自适应）。
            val mathPx = 15f * ctx.resources.displayMetrics.scaledDensity
            val mathColor = ContextCompat.getColor(ctx, R.color.ai_text)
            // 公式整图无法折行，按气泡内容可用宽度等比缩放以免凸出气泡；首帧未测量时用屏幕宽度估算。
            val dm = ctx.resources.displayMetrics
            val mathMaxW = if (container.width > 0) container.width
                else ((dm.widthPixels - dp(24)) * 0.92f).toInt() - dp(24)
            val math: MathResolver = { latex, block -> MathRenderer.drawable(ctx, latex, block, mathColor, mathPx, mathMaxW) }
            val segments = Markdown.parseSegments(text)
            // 仅保留会真正生成子 view 的段（代码块 / 表格 / 非空文本），并记住其原始索引（供「查看完整内容」按段取快照）。
            val items = segments.mapIndexed { idx, seg -> idx to seg }
                .filter { it.second.isCode || it.second.table != null || it.second.text.isNotBlank() }
            val sig = items.joinToString("#") { (idx, seg) ->
                when {
                    seg.isCode -> "C$idx:${seg.lang}"
                    seg.table != null -> "TB$idx:${(seg.table.header + seg.table.rows.flatten()).joinToString("\u0001").hashCode()}"
                    else -> "T$idx"
                }
            }
            // 结构签名不变 → 复用已有子 view，只更新文本，杜绝每帧 removeAllViews 造成的高度塌陷抖动。
            if (lastRenderSig == sig && container.childCount == items.size) {
                for ((k, pair) in items.withIndex()) {
                    val (idx, seg) = pair
                    val child = container.getChildAt(k)
                    if (seg.isCode) {
                        (child.tag as? ViewCodeBlockBinding)?.let { bindCodeBlock(it, seg.text, seg.lang, idx, items.size, source, live, relayoutMargins = false) }
                    } else if (child is TextView) {
                        val rendered = Markdown.render(seg.text, math)
                        if (child.text.toString() != rendered.toString()) child.text = SpannableStringBuilder(rendered)
                    }
                }
                return
            }
            lastRenderSig = sig
            container.removeAllViews()
            val inflater = LayoutInflater.from(ctx)
            for ((idx, seg) in items) {
                if (seg.table != null) {
                    val table = buildTableView(seg.table)
                    table.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (idx > 0) topMargin = dp(8)
                        if (idx < segments.size - 1) bottomMargin = dp(8)
                    }
                    container.addView(table)
                } else if (seg.isCode) {
                    val cb = ViewCodeBlockBinding.inflate(inflater, container, false)
                    cb.root.tag = cb
                    bindCodeBlock(cb, seg.text, seg.lang, idx, items.size, source, live, relayoutMargins = true)
                    container.addView(cb.root)
                } else {
                    val tv = TextView(ctx)
                    // 强制包成 SpannableStringBuilder：ColorOS 的 Editor.onTouchUpEvent 在文本可选时
                    // 会把 getText() 直接强转 Spannable，不包成可变类型会在用户抬手时 ClassCastException 崩溃。
                    tv.text = SpannableStringBuilder(Markdown.render(seg.text, math))
                    tv.textSize = 15f
                    tv.setTextColor(ContextCompat.getColor(ctx, R.color.ai_text))
                    tv.setTextIsSelectable(false)
                    tv.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (idx > 0) topMargin = dp(6)
                        if (idx < segments.size - 1) bottomMargin = dp(6)
                    }
                    container.addView(tv)
                }
            }
        }

        /**
         * 把 Markdown 表格渲染成真实表格视图：外层横向滚动，内层逐行单元格，列宽按内容测量（超 220dp 换行）。
         * 表头加粗 + 下划线，行间细分隔线；整体用半透明描边+底色框住，颜色用半透明黑叠加，浅/深主题都不打架。
         * 单元格走 Markdown.render，链接仍可被气泡层 findLinkAt 命中、点开。
         */
        private fun buildTableView(t: Table): View {
            val ctx = binding.root.context
            val density = ctx.resources.displayMetrics.density
            val scaledDensity = ctx.resources.displayMetrics.scaledDensity
            val cellPadX = (10 * density).toInt()
            val cellPadY = (8 * density).toInt()
            val cols = t.header.size
            if (cols == 0) return View(ctx)
            val cap = 220 * density
            val paint = android.graphics.Paint().apply { textSize = 14f * scaledDensity }
            val colW = IntArray(cols)
            for (c in 0 until cols) {
                var w = paint.measureText(t.header.getOrElse(c) { "" })
                for (r in t.rows) w = maxOf(w, paint.measureText(r.getOrElse(c) { "" }))
                colW[c] = (minOf(w, cap) + 2 * cellPadX).toInt()
            }
            val dividerColor = ContextCompat.getColor(ctx, R.color.divider)
            val outerBorderColor = ContextCompat.getColor(ctx, R.color.ai_border)
            val dividerW = density.toInt().coerceAtLeast(1)
            val total = colW.sum() + dividerW * (cols - 1)
            val textColor = ContextCompat.getColor(ctx, R.color.ai_text)

            fun cell(raw: String, c: Int, bold: Boolean): TextView = TextView(ctx).apply {
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(textColor)
                if (bold) setTypeface(Typeface.DEFAULT_BOLD)
                setPadding(cellPadX, cellPadY, cellPadX, cellPadY)
                isSingleLine = false
                maxLines = 40
                gravity = when (t.aligns.getOrElse(c) { "" }) {
                    "c" -> Gravity.CENTER
                    "r" -> Gravity.END or Gravity.CENTER_VERTICAL
                    else -> Gravity.START or Gravity.CENTER_VERTICAL
                }
                text = SpannableStringBuilder(Markdown.render(raw))
                layoutParams = LinearLayout.LayoutParams(colW[c], ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            fun rowLine(hPx: Int) = View(ctx).apply {
                setBackgroundColor(dividerColor)
                layoutParams = LinearLayout.LayoutParams(total, hPx.coerceAtLeast(1))
            }

            fun verticalDivider() = View(ctx).apply {
                setBackgroundColor(dividerColor)
                layoutParams = LinearLayout.LayoutParams(dividerW, ViewGroup.LayoutParams.MATCH_PARENT)
            }

            fun row(cells: List<String>, bold: Boolean): LinearLayout = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(total, ViewGroup.LayoutParams.WRAP_CONTENT)
                for (c in 0 until cols) {
                    addView(cell(cells.getOrElse(c) { "" }, c, bold))
                    if (c < cols - 1) addView(verticalDivider())
                }
            }

            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                val bg = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 8 * density
                    setStroke(dividerW, outerBorderColor)
                    setColor(android.graphics.Color.parseColor("#08000000"))
                }
                background = bg
            }
            container.addView(row(t.header, true))
            container.addView(rowLine((2 * density).toInt()))
            t.rows.forEachIndexed { i, r ->
                container.addView(row(r, false))
                if (i != t.rows.lastIndex) container.addView(rowLine(dividerW))
            }

            val scroll = android.widget.HorizontalScrollView(ctx).apply {
                addView(container, ViewGroup.LayoutParams(total, ViewGroup.LayoutParams.WRAP_CONTENT))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            // 表格上方的复制按钮：从解析后的完整 Table 生成 Markdown，复制的是全列全行（与横向滚动到哪无关）。
            val copyBtn = TextView(ctx).apply {
                text = "复制表格"
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(ContextCompat.getColor(ctx, R.color.primary))
                val pill = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 12 * density
                    setStroke(1, android.graphics.Color.parseColor("#33000000"))
                    setColor(android.graphics.Color.parseColor("#0A000000"))
                }
                background = pill
                setPadding((12 * density).toInt(), (5 * density).toInt(), (12 * density).toInt(), (5 * density).toInt())
                setOnClickListener { callbacks.onCopyCode(tableMarkdown(t)) }
            }
            val headerBar = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, (6 * density).toInt())
                addView(copyBtn)
            }
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                addView(headerBar)
                addView(scroll)
            }
        }

        /** 把解析出的表格序列化回完整 Markdown 表格文本：表头行 + 对齐分隔行 + 全部数据行（转义单元格内 | 与换行）。 */
        private fun tableMarkdown(t: Table): String {
            fun esc(s: String) = s.replace("|", "\\|").replace("\n", " ")
            val sb = StringBuilder()
            sb.append("| ").append(t.header.joinToString(" | ") { esc(it) }).append(" |\n")
            val sep = t.aligns.map { a -> when (a) { "c" -> ":---:"; "r" -> "---:"; "l" -> ":---"; else -> "---" } }
            sb.append("| ").append(sep.joinToString(" | ")).append(" |\n")
            for (r in t.rows) sb.append("| ").append(r.joinToString(" | ") { esc(it) }).append(" |\n")
            return sb.toString().trimEnd('\n')
        }

        /**
         * 让 Markdown 渲染出的蓝色链接（URLSpan）可点：轻点命中链接 → 内置浏览器打开。
         * 手势检测挂在气泡容器 binding.bubble 上：正文 TextView 不可点击、不消费 ACTION_DOWN，
         * 真正作为触摸目标收到 DOWN/UP 的是可长按的 bubble；只有它能拿到 UP，onSingleTapUp 才会触发。
         * 监听器 return false 把事件交回 bubble 自身 onTouchEvent，长按选字/滚动照常；
         * 长按走 onLongPress 不会误开浏览器。
         * 检测器与监听器每个 holder 只建一次：流式期间每 ~100ms 就重绑一次，若每次 bind 都新建
         * GestureDetector，第一击的记录就随旧检测器一起被丢掉，双击永远判不出来（只有生成结束后才好使）。
         */
        private var linkGesture: android.view.GestureDetector? = null
        private fun bindLinkTap() {
            if (linkGesture != null) return
            val bubble = binding.bubble
            val gesture = android.view.GestureDetector(bubble.context,
                object : android.view.GestureDetector.SimpleOnGestureListener() {
                    override fun onSingleTapUp(e: android.view.MotionEvent): Boolean {
                        val url = findLinkAt(bubble, e.x.toInt(), e.y.toInt())
                        if (url != null) {
                            android.util.Log.d("MyAI", "link tap -> open: $url")
                            callbacks.onOpenUrl(url)
                            return true
                        }
                        return false
                    }
                    // 双击思考/工具记录的内容 = 按这一块的小三角形，只影响命中的这一块
                    override fun onDoubleTap(e: android.view.MotionEvent): Boolean =
                        toggleBlockAt(bubble, e.x.toInt(), e.y.toInt())
                })
            linkGesture = gesture
            bubble.setOnTouchListener { _, ev -> gesture.onTouchEvent(ev); false }
        }

        /** 坐标命中「已打块 id 的内容区」就切换那一块的展开/收起。递归写法同 [findLinkAt]。 */
        private fun toggleBlockAt(v: View, x: Int, y: Int): Boolean {
            if (x < 0 || y < 0 || x >= v.width || y >= v.height) return false
            if (v is TextView) {
                val item = boundItem ?: return false
                return when (v.tag) {
                    LEGACY_REASONING -> {
                        item.expanded = !item.expanded
                        callbacks.onToggleReasoning(item)
                        true
                    }
                    is String -> {
                        val id = v.tag as String
                        val block = item.blocks.firstOrNull { it.id == id } ?: return false
                        if (!item.expandedBlockIds.add(id)) item.expandedBlockIds.remove(id)
                        blockViews[id]?.bind(item, block)
                        true
                    }
                    else -> false
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i)
                    if (toggleBlockAt(c, x - c.left, y - c.top)) return true
                }
            }
            return false
        }

        /** 把 bubble 坐标 (x,y) 逐层换算到子 View，命中其文字下的 URLSpan 则返回该链接。 */
        private fun findLinkAt(v: View, x: Int, y: Int): String? {
            if (x < 0 || y < 0 || x >= v.width || y >= v.height) return null
            if (v is TextView) {
                val layout = v.layout ?: return null
                val tx = x - v.totalPaddingLeft
                val ty = y - v.totalPaddingTop
                if (tx < 0 || ty < 0 || tx > v.width - v.paddingRight || ty > v.height - v.paddingBottom) return null
                val off = layout.getOffsetForHorizontal(layout.getLineForVertical(ty), tx.toFloat())
                val sp = v.text as? android.text.Spanned ?: return null
                val urls = sp.getSpans(off, off, android.text.style.URLSpan::class.java)
                return urls.firstOrNull()?.url
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i)
                    val r = findLinkAt(c, x - c.left, y - c.top)
                    if (r != null) return r
                }
            }
            return null
        }

        /** 该代码块是否是可画的 SVG（语言标记 svg / 标准根 / 本模型那种无壳片段）。 */
        private fun looksLikeSvg(lang: String, code: String): Boolean =
            com.example.myai.util.SvgChat.isSvgLang(lang) || com.example.myai.util.SvgChat.looksLikeSvg(code)

        /**
         * SVG 补壳后光栅化，交给全屏图片查看器（捏合/双击缩放都能用）。
         * 渲染失败只提示、保留源码，不静默吞掉内容。
         */
        private fun previewSvg(ctx: android.content.Context, code: String) {
            val dm = ctx.resources.displayMetrics
            val longSide = (maxOf(dm.widthPixels, dm.heightPixels) * 1.4f).toInt()
            val bmp = com.example.myai.util.SvgChat.renderBitmap(
                code, longSide, longSide, android.graphics.Color.WHITE
            )
            if (bmp == null) {
                android.widget.Toast.makeText(ctx, "SVG 解析失败：缺少根标签或语法有误", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            ImageViewer.showBitmap(ctx, bmp, "SVG 预览")
        }

        private fun previewBtnFor(btn: TextView, lang: String, code: String, open: () -> Unit) {
            val isHtml = looksLikeHtml(lang, code)
            val isSvg = !isHtml && looksLikeSvg(lang, code)
            btn.visibility = if (isHtml || isSvg) View.VISIBLE else View.GONE
            when {
                isHtml -> btn.setOnClickListener { open() }
                isSvg -> btn.setOnClickListener { previewSvg(btn.context, code) }
                else -> btn.setOnClickListener(null)
            }
        }

        /** 代码块子 view 的内容绑定：增量复用时只更新文本/截断/点击，不重设外边距，避免布局跳动。 */
        private fun bindCodeBlock(
            cb: ViewCodeBlockBinding,
            code: String,
            lang: String,
            idx: Int,
            total: Int,
            source: (() -> String)?,
            live: (() -> Boolean)?,
            relayoutMargins: Boolean
        ) {
            cb.tvLang.text = lang.ifBlank { "code" }
            cb.tvCode.text = code
            cb.btnCopyCode.setOnClickListener { callbacks.onCopyCode(code) }
            val maxLines = com.example.myai.data.Store.config.codeBlockLines
            val totalLines = code.count { it == '\n' } + 1
            val truncated = maxLines > 0 && totalLines > maxLines
            val open: () -> Unit = {
                openCodeViewer(
                    lang.ifBlank { "code" }, code, idx,
                    { (source?.invoke() ?: code).let { Markdown.parseSegments(it).getOrNull(idx)?.text ?: code } },
                    { live?.invoke() ?: false }
                )
            }
            // 只有 HTML 块才出现「预览」（在复制左边）：点开 = 手动浏览器加载这段本地内容，不落盘。
            previewBtnFor(cb.btnPreviewCode, lang, code) { previewHtml(cb.root.context, code) }
            // 轻点整块代码区 → 进全屏；长按 → 对代码文字拉起自绘「选取文字」浮层（绕开原生选择崩溃）。
            cb.hsvCode.onTap = open
            cb.hsvCode.onLongPressContent = { rx, ry -> callbacks.onCodeSelect(cb.tvCode, rx, ry) }
            if (truncated) {
                cb.tvCode.maxLines = maxLines
                cb.fadeOverlay.visibility = View.VISIBLE
                // 「查看完整内容」独立行（代码块下方，不再遮代码），点击同样进全屏。
                cb.tvViewFull.visibility = View.VISIBLE
                cb.tvViewFull.setOnClickListener { open() }
            } else {
                cb.tvCode.maxLines = Int.MAX_VALUE
                cb.fadeOverlay.visibility = View.GONE
                cb.tvViewFull.visibility = View.GONE
                cb.tvViewFull.setOnClickListener(null)
            }
            if (relayoutMargins) {
                cb.root.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = dp(8)
                    if (idx < total - 1) bottomMargin = dp(8)
                }
            }
        }

        /**
         * 豆包式「查看完整内容」全屏代码窗口：顶栏是复制（html 块再加一个预览），正文逐行带行号；
         * 模型流式输出时按当前块快照持续刷新。独立 Dialog 窗口，不触碰气泡内文字选择，避免 MTK/ColorOS 崩溃路径。
         */
        private fun openCodeViewer(
            lang: String,
            initial: String,
            segIndex: Int,
            codeSource: () -> String,
            isLive: () -> Boolean
        ) {
            val ctx = binding.root.context
            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(ContextCompat.getColor(ctx, R.color.ai_bubble))
            }
            val topBar = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(ContextCompat.getColor(ctx, R.color.code_header_bg))
                setPadding(dp(4), dp(10), dp(10), dp(10))
            }
            val title = TextView(ctx).apply {
                text = lang
                textSize = 15f
                typeface = Typeface.MONOSPACE
                setTextColor(ContextCompat.getColor(ctx, R.color.code_lang))
                setPadding(dp(8), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val copyBtn = TextView(ctx).apply {
                text = "复制"
                textSize = 14f
                setTextColor(ContextCompat.getColor(ctx, R.color.primary))
                setBackgroundResource(android.R.drawable.list_selector_background)
                setPadding(dp(14), dp(4), dp(14), dp(4))
            }
            // 预览按钮与气泡内代码块同一判据（html/svg 才出现），放在复制左边。
            val previewBtn = TextView(ctx).apply {
                text = "预览"
                textSize = 14f
                setTextColor(ContextCompat.getColor(ctx, R.color.primary))
                setBackgroundResource(android.R.drawable.list_selector_background)
                setPadding(dp(14), dp(4), dp(14), dp(4))
                val html = looksLikeHtml(lang, initial)
                visibility = if (html || looksLikeSvg(lang, initial)) View.VISIBLE else View.GONE
                setOnClickListener {
                    if (looksLikeHtml(lang, codeSource())) previewHtml(ctx, codeSource())
                    else previewSvg(ctx, codeSource())
                }
            }
            topBar.addView(title)
            topBar.addView(previewBtn)
            topBar.addView(copyBtn)
            root.addView(topBar, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            // 行号列（固定不横滚）+ 整段代码（不换行、横向滚动）：合到一个 TextView 才能像外面那样跨行长按选字。
            val vScroll = ScrollView(ctx)
            val hRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(10), dp(10), dp(10), dp(20))
            }
            val numTv = TextView(ctx).apply {
                typeface = Typeface.MONOSPACE
                textSize = 13f
                setTextColor(ContextCompat.getColor(ctx, R.color.code_lang))
                gravity = Gravity.END
                setPadding(0, 0, dp(12), 0)
            }
            val hScroll = android.widget.HorizontalScrollView(ctx)
            val codeTv = TextView(ctx).apply {
                typeface = Typeface.MONOSPACE
                textSize = 13f
                setTextColor(ContextCompat.getColor(ctx, R.color.code_fg))
                setHorizontallyScrolling(true)
                setTextIsSelectable(false)
            }
            hScroll.addView(codeTv, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            hRow.addView(numTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            hRow.addView(hScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            vScroll.addView(hRow, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            root.addView(vScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

            fun render() {
                val code = codeSource()
                if (codeTv.text.toString() != code) codeTv.text = code
                val nums = (1..(code.count { it == '\n' } + 1)).joinToString("\n")
                if (numTv.text.toString() != nums) numTv.text = nums
                // 流式输出里 html/svg 可能后才认得出来（语言标记或标签后落），按钮跟着最新内容走。
                val wantPreview = looksLikeHtml(lang, code) || looksLikeSvg(lang, code)
                if ((previewBtn.visibility == View.VISIBLE) != wantPreview)
                    previewBtn.visibility = if (wantPreview) View.VISIBLE else View.GONE
            }
            render()

            val dialog = Dialog(ctx)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.setContentView(root)
            copyBtn.setOnClickListener { callbacks.onCopyCode(codeSource()) }
            dialog.setOnKeyListener { _, keyCode, event ->
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                    dialog.dismiss(); true
                } else false
            }

            // 长按代码正文 → 自绘浮层选字，与气泡外一致（绕开 MTK/ColorOS 原生选择崩溃）。
            // 浮层必须挂进本 Dialog 自己的 content 窗口，挂到 Activity content 会被 Dialog 盖住、收不到触摸。
            val act = ctx as? android.app.Activity
            var selector: BubbleTextSelector? = null
            val gesture = android.view.GestureDetector(ctx, object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onLongPress(e: android.view.MotionEvent) {
                    val a = act ?: return
                    selector?.dismiss()
                    selector = BubbleTextSelector(a).also {
                        it.start(
                            codeTv, e.rawX.toInt(), e.rawY.toInt(),
                            onQuote = { picked -> callbacks.onQuoteText(picked) },
                            onDismissed = { selector = null },
                            host = dialog.findViewById<ViewGroup>(android.R.id.content)
                        )
                    }
                }
            })
            // 监听器不消费，手势观察后把事件交回父容器，纵向(ScrollView)/横向(HorizontalScrollView)滚动照常。
            codeTv.setOnTouchListener { _, ev -> gesture.onTouchEvent(ev); false }

            val handler = Handler(Looper.getMainLooper())
            var polling = true
            val tick = object : Runnable {
                override fun run() {
                    if (!polling) return
                    // 仅当用户本来就停在底部时才自动跟随；用户往上翻看时不再抢滚动。
                    val content = vScroll.getChildAt(0)
                    val atBottom = content == null || content.bottom <= vScroll.height + vScroll.scrollY + dp(40)
                    render()
                    if (isLive()) {
                        if (atBottom) vScroll.post { vScroll.fullScroll(View.FOCUS_DOWN) }
                        handler.postDelayed(this, 120)
                    }
                }
            }
            dialog.setOnDismissListener { polling = false; handler.removeCallbacks(tick); selector?.dismiss() }
            dialog.window?.apply {
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setWindowAnimations(android.R.style.Animation_Activity)
            }
            try {
                dialog.show()
                if (isLive()) handler.postDelayed(tick, 120)
            } catch (_: Exception) {
                polling = false
            }
        }

        private fun dp(v: Int): Int = (v * binding.root.context.resources.displayMetrics.density).toInt()
    }

    // ---- 系统提示 ----

    class NoteHolder(val binding: ItemChatNoteBinding) : RecyclerView.ViewHolder(binding.root)

    /** 只接受应用私有目录中的普通本地文件；canonicalPath 同时拦截 ../ 和符号链接逃逸。 */
    private fun localMediaFile(context: Context, path: String?): File? = try {
        val input = path?.let { File(it) }
        if (input == null || !input.isAbsolute || path?.contains("://") == true) null
        else {
            val file = input.canonicalFile
            val roots = listOfNotNull(context.filesDir, context.cacheDir,
                context.getExternalFilesDir(null), context.externalCacheDir)
            file.takeIf {
                it.isFile && it.canRead() && roots.any { root ->
                    it.path.startsWith(root.canonicalPath + File.separator)
                }
            }
        }
    } catch (_: Exception) { null }

    /** 工具块/用户视频的媒体展示：视频只渲染可点击占位块，图片渲染缩略图，点击均进全屏查看器。 */
    private inner class MediaView(context: Context) : LinearLayout(context) {
        private var sourceKey: String? = null

        init {
            orientation = VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // 内嵌播放器已移除（改全屏查看器），此处保留空实现供复用方调用。
        fun stop() {}

        override fun onDetachedFromWindow() {
            stop()
            super.onDetachedFromWindow()
        }

        fun bind(att: Attachment) {
            val file = localMediaFile(context, att.sourcePath)
            val key = "${att.sourcePath}|${att.mediaType}|${att.isImage}|${file?.length()}|${file?.lastModified()}"
            if (sourceKey == key) return
            stop()
            removeAllViews()
            sourceKey = key
            if (file == null) {
                addView(TextView(context).apply { text = "媒体文件不存在或不在应用私有目录中" })
                return
            }
            when {
                att.isAudio || att.mediaType?.startsWith("audio/") == true -> bindAudio(att)
                att.mediaType?.startsWith("video/") == true -> bindVideo(att)
                att.isImage || att.mediaType?.startsWith("image/") == true -> {
                    val bitmap = loadThumb(att.copy(sourcePath = file.path, base64 = null))
                    if (bitmap == null) {
                        addView(TextView(context).apply { text = "图片无法读取" })
                    } else {
                        addView(ImageView(context).apply {
                            adjustViewBounds = true
                            maxHeight = mediaDp(220)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            contentDescription = "图片附件，点击查看大图"
                            setImageBitmap(bitmap)
                            setOnClickListener { ImageViewer.show(context, listOf(att), 0, att.fileName) }
                        }, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    }
                }
                else -> addView(TextView(context).apply { text = "不支持的媒体类型" })
            }
        }

        private fun bindAudio(att: Attachment) {
            val density = resources.displayMetrics.density
            fun dp(v: Int) = (v * density).toInt()
            val row = LinearLayout(context)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = android.view.Gravity.CENTER_VERTICAL
            row.setPadding(dp(12), dp(12), dp(12), dp(12))
            row.isClickable = true
            val icon = TextView(context).apply {
                text = "▶"
                textSize = 18f
                setPadding(0, 0, dp(10), 0)
            }
            val label = TextView(context).apply {
                text = "音频 · ${att.fileName}\n点击进入播放器：暂停 / 倍速 / 拖动进度 / 下载"
                textSize = 13f
            }
            row.addView(icon)
            row.addView(label)
            row.setOnClickListener {
                val f = localMediaFile(context, att.sourcePath)
                if (f != null) {
                    com.example.myai.PlayerActivity.open(context, f.absolutePath, att.fileName, att.mediaType)
                } else {
                    android.widget.Toast.makeText(context, "音频文件不存在或已被清理", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        private fun bindVideo(att: Attachment) {
            // 气泡内不再内嵌播放（沿用 bind 阶段不碰媒体、不发起任何加载的约定）；
            // 这里只渲染一个可点击占位块，点击后在带控制条+下载的全屏查看器里播放。
            val density = resources.displayMetrics.density
            val frame = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10 * density
                    setColor(0xFF1C1C1E.toInt())
                }
                isClickable = true
                contentDescription = "视频附件，点击查看"
                setOnClickListener { showVideoViewer(context, att) }
            }
            val badge = TextView(context).apply {
                text = "▶"
                setTextColor(Color.WHITE)
                textSize = 24f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x99000000.toInt())
                }
            }
            val badgeSize = (56 * density).toInt()
            frame.addView(badge, FrameLayout.LayoutParams(badgeSize, badgeSize, Gravity.CENTER))
            addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, mediaDp(200)))
            addView(TextView(context).apply {
                text = "视频 · 点击查看"
                setTextColor(0xFF8E8E93.toInt())
                textSize = 12f
                setPadding(0, mediaDp(6), 0, 0)
            })
        }

        private fun mediaDp(value: Int) = (value * resources.displayMetrics.density).toInt()
    }

    // ---- 全屏查看（图片走共用 ImageViewer，视频在本类里带控制条）----

    private var videoDialog: Dialog? = null

    /** 全屏查看器右上角统一顶栏：下载(↓) + 关闭(✕)，两个圆形半透明按钮。 */
    private fun mediaTopBar(context: Context, att: Attachment, kind: String, onClose: () -> Unit): LinearLayout {
        val density = context.resources.displayMetrics.density
        val size = (40 * density).toInt()
        val gap = (8 * density).toInt()
        fun icon(text: String, desc: String, onClick: () -> Unit) = TextView(context).apply {
            this.text = text
            contentDescription = desc
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x66000000.toInt())
            }
            setOnClickListener { onClick() }
        }
        val download = icon("↓", "下载") { downloadAttachment(context, att, kind) }
        val close = icon("✕", "关闭") { onClose() }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(download, LinearLayout.LayoutParams(size, size).apply { rightMargin = gap })
            addView(close, LinearLayout.LayoutParams(size, size))
        }
    }

    /**
     * 全屏视频查看器：黑底 VideoView + 系统控制条，右上角 ↓下载 / ✕关闭。
     * 仅在此处 setVideoURI 并自动播放（遵循 bind 阶段不碰媒体的约定）；
     * Dialog 自身承载内容、不挂外部悬浮层，规避 MTK/ColorOS 全屏 EGL 崩溃。
     */
    private fun showVideoViewer(context: Context, att: Attachment) {
        val file = localMediaFile(context, att.sourcePath)
        if (file == null) {
            Toast.makeText(context, "视频文件不存在或已丢失", Toast.LENGTH_SHORT).show()
            return
        }
        videoDialog?.dismiss()
        val density = context.resources.displayMetrics.density
        val player = VideoView(context)
        val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        root.addView(player, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        val controls = MediaController(context)
        controls.setAnchorView(player)
        player.setMediaController(controls)
        val pad = (12 * density).toInt()
        root.addView(mediaTopBar(context, att, "VID") { videoDialog?.dismiss() },
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END).apply { setMargins(pad, pad, pad, pad) })
        val dlg = Dialog(context)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.setContentView(root, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        dlg.setOnDismissListener {
            runCatching { player.stopPlayback() }
            if (videoDialog === dlg) videoDialog = null
        }
        videoDialog = dlg
        try {
            dlg.window?.apply {
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.BLACK))
            }
            player.setOnErrorListener { _, _, _ ->
                Toast.makeText(context, "视频无法播放", Toast.LENGTH_SHORT).show(); true
            }
            player.setOnPreparedListener { it.start() }
            player.setVideoURI(Uri.fromFile(file))
            dlg.show()
        } catch (_: Exception) {
            if (videoDialog === dlg) videoDialog = null
        }
    }

    /** 把附件原图/原视频字节下载到 Download/myai/tpsp；本地文件优先，回退 base64。 */
    private fun downloadAttachment(context: Context, att: Attachment, kind: String) {
        val bytes: ByteArray = run {
            val f = localMediaFile(context, att.sourcePath)
            if (f != null) runCatching { f.readBytes() }.getOrNull()
            else if (!att.base64.isNullOrEmpty()) runCatching {
                android.util.Base64.decode(att.base64, android.util.Base64.DEFAULT)
            }.getOrNull()
            else null
        } ?: run {
            Toast.makeText(context, "文件不存在或已丢失", Toast.LENGTH_SHORT).show()
            return
        }
        val ext = mediaExt(att, kind)
        val mime = att.mediaType ?: if (kind == "VID") "video/mp4" else "image/jpeg"
        val name = com.example.myai.data.DownloadSaver.timestampName(if (kind == "VID") "VID" else "IMG", ext)
        val ok = com.example.myai.data.DownloadSaver.save(context, name, mime, bytes)
        Toast.makeText(context,
            if (ok) "已下载到 Download/myai/tpsp" else "保存失败（存储权限或空间）",
            Toast.LENGTH_SHORT).show()
    }

    /** 由 mediaType / 文件名推断扩展名，缺省按类型给 jpg/mp4。 */
    private fun mediaExt(att: Attachment, kind: String): String {
        val mt = att.mediaType ?: ""
        for ((k, v) in mapOf(
            "png" to "png", "gif" to "gif", "webp" to "webp", "bmp" to "bmp", "heic" to "heic",
            "mp4" to "mp4", "quicktime" to "mov", "3gpp" to "3gp", "webm" to "webm", "matroska" to "mkv"
        )) if (mt.contains(k)) return v
        val byName = (att.fileName ?: att.sourcePath ?: "").substringAfterLast('.', "").lowercase()
        if (byName.length in 2..4 && byName.all { it.isLetterOrDigit() }) return byName
        return if (kind == "VID" || mt.startsWith("video/")) "mp4" else "jpg"
    }

    // ---- 缩略图加载（内存缓存，避免流式刷新时重复解码）----

    private fun loadThumb(att: Attachment): Bitmap? {
        val key = att.sourcePath ?: ("b64:" + (att.base64?.hashCode() ?: return null))
        thumbCache.get(key)?.let { return it }
        return try {
            val bmp = if (att.sourcePath != null && File(att.sourcePath!!).exists()) {
                decodeScaled(att.sourcePath!!)
            } else if (!att.base64.isNullOrEmpty()) {
                val bytes = android.util.Base64.decode(att.base64, android.util.Base64.DEFAULT)
                decodeScaledBytes(bytes)
            } else null
            if (bmp != null) thumbCache.put(key, bmp)
            bmp
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    private fun decodeScaled(path: String, maxEdge: Int = 512): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxEdge) }
        return BitmapFactory.decodeFile(path, opts)
    }

    private fun decodeScaledBytes(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight) }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun sampleSize(w: Int, h: Int, maxEdge: Int = 512): Int {
        var sample = 1
        while (w / sample > maxEdge || h / sample > maxEdge) sample *= 2
        return sample
    }
}
