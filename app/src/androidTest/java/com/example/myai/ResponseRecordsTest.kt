package com.example.myai

import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.myai.data.MsgRole
import com.example.myai.data.ResponseBlock
import com.example.myai.data.SessionMessage
import com.example.myai.ui.ChatAdapter
import com.example.myai.ui.ChatItem
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ResponseRecordsTest {
    @Test fun recordsExpandAndUpdateWithoutReplacingToolView() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val adapter = ChatAdapter(object : ChatAdapter.Callbacks {
                    override fun onCopy(item: ChatItem) {}
                    override fun onRegen(item: ChatItem) {}
                    override fun onDelete(item: ChatItem) {}
                    override fun onSpeak(item: ChatItem) {}
                    override fun onToggleReasoning(item: ChatItem) {}
                    override fun onCopyCode(code: String) {}
                })
                val blocks = listOf(
                    ResponseBlock(kind = "reasoning", text = "第一段思考", status = "completed"),
                    ResponseBlock(kind = "text", text = "先计算一下", status = "completed"),
                    ResponseBlock(id = "call1", kind = "tool", name = "calculator", arguments = "{\"expression\":\"2+3\"}")
                )
                val item = ChatItem(MsgRole.Assistant, streaming = true, blocks = blocks)
                adapter.items.add(item)
                val parent = FrameLayout(activity)
                val holder = adapter.onCreateViewHolder(parent, 1) as ChatAdapter.AssistantHolder
                parent.addView(holder.itemView)
                val dialog = Dialog(activity)
                dialog.setContentView(parent)
                dialog.show()
                try {
                    adapter.onBindViewHolder(holder, 0)
                    fun texts(view: View): List<TextView> = if (view is ViewGroup)
                        (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
                    else if (view is TextView) listOf(view) else emptyList()
                    fun find(text: String) = texts(holder.itemView).first { it.text.toString().contains(text) }
                    val header = find("计算器 · 调用中")
                    header.performClick()
                    assertTrue(find("2+3").visibility == View.VISIBLE)
                    assertTrue(find("等待结果").visibility == View.VISIBLE)
                    val toolView = holder.binding.llContent.getChildAt(2)
                    val imageFile = java.io.File.createTempFile("media-ui", ".png", activity.cacheDir)
                    val bitmap = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
                    imageFile.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                    bitmap.recycle()
                    val media = com.example.myai.data.Attachment(fileName = imageFile.name, isImage = true,
                        mediaType = "image/png", sourcePath = imageFile.path)
                    item.blocks = blocks.map { if (it.id == "call1") it.copy(status = "completed", result = "{\"result\":\"5\"}", media = media) else it.copy() } + listOf(
                        ResponseBlock(kind = "reasoning", text = "第二段思考", status = "completed"),
                        ResponseBlock(kind = "text", text = "结果为5", status = "completed")
                    )
                    item.streaming = false
                    adapter.onBindViewHolder(holder, 0)
                    assertSame(toolView, holder.binding.llContent.getChildAt(2))
                    assertSame(header, find("计算器 · 调用完成"))
                    assertTrue(find("result").visibility == View.VISIBLE)
                    assertEquals(5, holder.binding.llContent.childCount)
                    assertEquals(2, texts(holder.itemView).count { it.text.toString().contains("已思考") })
                    header.performClick()
                    assertEquals(View.GONE, find("result").visibility)
                    fun imageViews(view: View): List<android.widget.ImageView> = if (view is ViewGroup)
                        (0 until view.childCount).flatMap { imageViews(view.getChildAt(it)) }
                    else if (view is android.widget.ImageView) listOf(view) else emptyList()
                    val image = imageViews(toolView).single()
                    assertEquals(View.VISIBLE, image.visibility)
                    assertNotNull(image.drawable)
                    image.performClick()
                    imageFile.delete()
                    item.isError = true
                    item.text = "测试网络错误"
                    adapter.onBindViewHolder(holder, 0)
                    assertEquals(6, holder.binding.llContent.childCount)
                    assertTrue(find("测试网络错误").isShown)
                } finally {
                    dialog.dismiss()
                }
            }
        }
    }

    @Test fun recordsSurvivePersistence() {
        val message = SessionMessage(MsgRole.Assistant, "答案", blocks = listOf(
            ResponseBlock(kind = "reasoning", text = "思考", status = "completed"),
            ResponseBlock(kind = "tool", name = "calculator", arguments = "{}", result = "5", status = "completed"),
            ResponseBlock(kind = "text", text = "答案", status = "completed")
        ))
        assertEquals(message.blocks, SessionMessage.fromJson(message.toJson()).blocks)
    }
}
