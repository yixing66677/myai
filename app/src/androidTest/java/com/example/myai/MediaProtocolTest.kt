package com.example.myai

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import com.example.myai.data.*
import com.example.myai.net.ChatApi
import com.example.myai.net.Skills
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MediaProtocolTest {
    @Test fun imageGenerationSavesBase64Response() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val bitmap = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
        val bytes = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes)
        bitmap.recycle()
        val encoded = android.util.Base64.encodeToString(bytes.toByteArray(), android.util.Base64.NO_WRAP)
        val server = java.net.ServerSocket(0).apply { soTimeout = 10000 }
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val request = executor.submit<String> {
                server.accept().use { socket ->
                    socket.soTimeout = 10000
                    val input = socket.getInputStream().buffered()
                    fun line(): String {
                        val out = java.io.ByteArrayOutputStream()
                        while (true) {
                            val ch = input.read()
                            check(ch >= 0)
                            if (ch == 10) return out.toString("UTF-8").trimEnd('\r')
                            out.write(ch)
                        }
                    }
                    val first = line()
                    assertTrue(first.startsWith("POST /images/generations "))
                    var length = 0
                    while (true) {
                        val header = line()
                        if (header.isEmpty()) break
                        if (header.startsWith("Content-Length:", true)) length = header.substringAfter(':').trim().toInt()
                    }
                    val body = ByteArray(length)
                    var offset = 0
                    while (offset < length) {
                        val count = input.read(body, offset, length - offset)
                        check(count > 0)
                        offset += count
                    }
                    val response = "{\"data\":[{\"b64_json\":\"$encoded\"}]}".toByteArray()
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${response.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(response)
                        flush()
                    }
                    String(body, Charsets.UTF_8)
                }
            }
            val media = kotlinx.coroutines.runBlocking {
                com.example.myai.net.MediaApi.generate(context,
                    ModelConfig(baseUrl = "http://127.0.0.1:${server.localPort}", modelId = "image-test", apiKey = "test"),
                    "image", "画一张测试图", "", {}, {}, { true })
            }
            try {
                val captured = JSONObject(request.get(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("image-test", captured.getString("model"))
                assertEquals(1, captured.getInt("n"))
                assertEquals("画一张测试图", captured.getString("prompt"))
                assertTrue(media.isImage)
                assertEquals("image/png", media.mediaType)
                assertTrue(File(media.sourcePath!!).isFile)
            } finally { File(media.sourcePath!!).delete() }
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun routesCapabilitiesIndependently() {
        val primary = ModelConfig(imageOutput = true)
        val secondary = ModelConfig(imageOutput = true, videoOutput = true)
        assertSame(primary, Skills.mediaModel("generate_image", primary, secondary))
        assertSame(secondary, Skills.mediaModel("generate_video", primary, secondary))
        assertNull(Skills.mediaModel("generate_video", primary, null))
        val restored = ModelConfig.fromJson(secondary.copy(videoUnderstanding = true).toJson())
        assertTrue(restored.imageOutput && restored.videoOutput && restored.videoUnderstanding)
    }

    @Test fun disabledMediaToolsAreOmitted() {
        val original = Store.config
        try {
            Store.config = AppConfig(imageGenerationEnabled = true)
            val model = ModelConfig(imageOutput = true, videoOutput = true)
            assertEquals(1, Skills.mediaTools(model).length())
            Skills.setEnabled("generate_image", false)
            assertEquals(0, Skills.mediaTools(model).length())
            assertTrue(JSONObject(Skills.execute("generate_image", "{}")).getString("error").contains("当前已禁用"))
        } finally { Store.config = original }
    }

    @Test fun nativeVideoUsesVideoUrlAndOnlyLatestUserCarriesIt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File.createTempFile("video-protocol", ".mp4", context.cacheDir)
        try {
            file.writeBytes(byteArrayOf(1, 2, 3))
            val attachment = Attachment(fileName = "video.mp4", mediaType = "video/mp4", sourcePath = file.path)
            val video = SessionMessage(MsgRole.User, "分析视频", attachments = mutableListOf(attachment))
            val request = JSONObject(ChatApi.buildRequestJson("test", listOf(video), "", ""))
            val content = request.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
            val part = (0 until content.length()).map { content.getJSONObject(it) }.first { it.getString("type") == "video_url" }
            assertEquals("data:video/mp4;base64,AQID", part.getJSONObject("video_url").getString("url"))
            assertFalse(content.toString().contains("image_url"))
            val history = JSONObject(ChatApi.buildRequestJson("test", listOf(video, SessionMessage(MsgRole.User, "继续")), "", ""))
            assertFalse(history.toString().contains("video_url"))
            val block = ResponseBlock(kind = "tool", status = "completed", media = attachment)
            assertEquals(attachment.sourcePath, ResponseBlock.fromJson(block.toJson()).media?.sourcePath)
        } finally { file.delete() }
    }
}
