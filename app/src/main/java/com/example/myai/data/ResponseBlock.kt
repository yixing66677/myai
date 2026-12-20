package com.example.myai.data

import org.json.JSONObject
import java.util.UUID

data class ResponseBlock(
    val id: String = UUID.randomUUID().toString(),
    val kind: String,
    var text: String = "",
    var name: String = "",
    var arguments: String = "",
    var result: String = "",
    var status: String = "running",
    var expanded: Boolean = false,
    var media: Attachment? = null,
    /** 一次工具返回的附加媒体（第二张以后的图片、音频）；主媒体在 [media]。 */
    var mediaExtras: MutableList<Attachment> = mutableListOf()
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("kind", kind).put("text", text).put("name", name)
        .put("arguments", arguments).put("result", result).put("status", status)
        .put("media", media?.toJson() ?: JSONObject.NULL)
        .put("MediaExtras", org.json.JSONArray().apply { mediaExtras.forEach { put(it.toJson()) } })

    companion object {
        fun fromJson(o: JSONObject): ResponseBlock {
            val extras = mutableListOf<Attachment>()
            o.optJSONArray("MediaExtras")?.let { arr ->
                for (i in 0 until arr.length()) extras.add(Attachment.fromJson(arr.getJSONObject(i)))
            }
            return ResponseBlock(
                id = o.getString("id"), kind = o.getString("kind"), text = o.optString("text"),
                name = o.optString("name"), arguments = o.optString("arguments"),
                result = o.optString("result"),
                status = o.optString("status", "completed").let { if (it == "running") "cancelled" else it },
                media = o.optJSONObject("media")?.let { Attachment.fromJson(it) },
                mediaExtras = extras
            )
        }
    }
}

class ResponseTimeline {
    private val blocks = mutableListOf<ResponseBlock>()

    @Synchronized fun append(kind: String, text: String) {
        if (text.isEmpty()) return
        val last = blocks.lastOrNull()
        if (last?.kind == kind && last.status == "running") last.text += text
        else {
            finishText()
            blocks.add(ResponseBlock(kind = kind, text = text))
        }
    }

    @Synchronized fun tool(block: ResponseBlock) {
        finishText()
        val index = blocks.indexOfFirst { it.id == block.id }
        if (index < 0) blocks.add(block.copy()) else blocks[index] = block.copy()
    }

    private fun finishText() {
        blocks.filter { it.kind != "tool" && it.status == "running" }.forEach { it.status = "completed" }
    }

    @Synchronized fun finish(status: String = "completed") {
        blocks.filter { it.status == "running" }.forEach { it.status = status }
    }

    @Synchronized fun snapshot(): List<ResponseBlock> = blocks.map { it.copy() }

    @Synchronized fun reset() { blocks.clear() }
}
