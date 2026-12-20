package com.example.myai

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.MenuItem
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.example.myai.databinding.ActivityAttachmentTextEditorBinding

/**
 * 附件正文查看/编辑器：让用户看清「浏览器/文档到底给了模型什么」并手动删垃圾。
 * mode=edit（待发送附件）：可编辑 + 顶部「保存」回写 extractedText；返回=取消。
 * mode=view（历史消息附件）：只读，不可编辑、无保存。
 * mode=input（聊天输入框全屏编辑）：顶部「收起」，左上返回也带回文本——长消息里改中间一句用。
 */
class AttachmentTextEditorActivity : AppCompatActivity() {

    private lateinit var b: ActivityAttachmentTextEditorBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        com.example.myai.data.Store.init(this)
        com.example.myai.util.ThemeHelper.apply()
        b = ActivityAttachmentTextEditorBinding.inflate(layoutInflater)
        setContentView(b.root)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val mode = intent.getStringExtra("mode") ?: "edit"
        val title = intent.getStringExtra("title").orEmpty().ifBlank { "附件正文" }
        val url = intent.getStringExtra("url").orEmpty()
        val text = intent.getStringExtra("text").orEmpty()

        b.toolbar.title = if (mode == "view") "$title（只读）" else title
        b.toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        // 全屏改输入内容时左上返回同样要带回文本——用户在那儿打了一大段，返回键不该吞掉。
        b.toolbar.setNavigationOnClickListener { if (mode == "input") closeWithText() else finish() }

        b.etText.setText(text)
        b.etText.setSelection(0)
        updateMeta(text.length, url)

        if (mode == "view") {
            b.etText.keyListener = null
            b.etText.isCursorVisible = false
        } else {
            b.etText.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) = updateMeta(s?.length ?: 0, url)
            })
            // 全屏改输入内容时顶部按钮叫「收起」，编辑附件正文叫「保存」，动作完全一样：带当前文本回调用方。
            b.toolbar.menu.add(if (mode == "input") "收起" else "保存").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            b.toolbar.setOnMenuItemClickListener { closeWithText(); true }
            if (mode == "input") {
                b.etText.setSelection(b.etText.text?.length ?: 0)
                b.etText.post {
                    b.etText.requestFocus()
                    val im = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                    im?.showSoftInput(b.etText, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
    }

    /** 带当前文本交回调用方（附件编辑回写 extractedText；全屏输入回写输入框）。 */
    private fun closeWithText() {
        setResult(RESULT_OK, Intent().putExtra("text", b.etText.text?.toString() ?: ""))
        finish()
    }

    private fun updateMeta(len: Int, url: String) {
        b.tvMeta.text = if (url.isNotBlank()) "$url\n字符数：$len" else "字符数：$len"
    }
}
