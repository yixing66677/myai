package com.example.myai

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.myai.data.AppConfig
import com.example.myai.data.MsgRole
import com.example.myai.data.SessionMessage
import com.example.myai.data.Store
import com.example.myai.net.ChatApi
import com.example.myai.net.Skills
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SkillsProtocolTest {
    @Test fun configurationAndExecutionGate() {
        val previous = Store.config
        try {
            Store.config = AppConfig(calculatorEnabled = true)
            assertTrue(AppConfig.fromJson(Store.config.toJson()).calculatorEnabled)
            assertEquals(1, Skills.tools().length())
            assertEquals("0.3", JSONObject(Skills.execute("calculator", "{\"expression\":\"0.1+0.2\"}")).getString("result"))
            Store.config.calculatorEnabled = false
            assertEquals(0, Skills.tools().length())
            val denied = JSONObject(Skills.execute("calculator", "not json"))
            assertEquals("技能 计算器 当前已禁用，无法调用，请不要尝试使用该工具。", denied.getString("error"))
            Store.config.calculatorEnabled = true
            assertTrue(JSONObject(Skills.execute("calculator", "{\"expression\":\"1/0\"}")).has("error"))
            assertTrue(JSONObject(Skills.execute("unknown", "{}")).has("error"))
        } finally {
            Store.config = previous
        }
    }

    @Test fun fragmentedCallsReturnResultsAndContinue() = checkConversation(false, false)
    @Test fun disabledForcedCallsReturnDenialAndContinue() = checkConversation(true, false)
    @Test fun disablingAfterRequestPreventsExecution() = checkConversation(false, true)

    private fun checkConversation(disabled: Boolean, disableBeforeExecution: Boolean) {
        val previous = Store.config
        val executor = Executors.newSingleThreadExecutor()
        ServerSocket(0).use { server ->
            server.soTimeout = 10000
            try {
                Store.config = AppConfig(calculatorEnabled = !disabled)
                val requests = executor.submit<List<JSONObject>> {
                    val captured = mutableListOf<JSONObject>()
                    repeat(2) { round ->
                        server.accept().use { socket ->
                            socket.soTimeout = 10000
                            val input = socket.getInputStream().buffered()
                            fun line(): String {
                                val bytes = java.io.ByteArrayOutputStream()
                                while (true) {
                                    val value = input.read()
                                    check(value >= 0)
                                    if (value == 10) return bytes.toString("UTF-8").trimEnd('\r')
                                    bytes.write(value)
                                }
                            }
                            var length = 0
                            while (true) {
                                val header = line()
                                if (header.isEmpty()) break
                                if (header.startsWith("Content-Length:", true)) length = header.substringAfter(':').trim().toInt()
                            }
                            val bytes = ByteArray(length)
                            var read = 0
                            while (read < length) {
                                val count = input.read(bytes, read, length - read)
                                check(count > 0)
                                read += count
                            }
                            captured.add(JSONObject(String(bytes, Charsets.UTF_8)))
                            val events = if (round == 0) listOf(
                                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"calculator","arguments":"{\"expression\":"}}]}}]}""",
                                """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"2+3\"}"}}]},"finish_reason":"tool_calls"}]}"""
                            ) else listOf("""{"choices":[{"delta":{"content":"完成"},"finish_reason":"stop"}]}""")
                            val body = (events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n").toByteArray(Charsets.UTF_8)
                            val output = socket.getOutputStream()
                            output.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            output.write(body)
                            output.flush()
                        }
                    }
                    captured
                }
                val answer = StringBuilder()
                runBlocking {
                    ChatApi.stream(
                        baseUrl = "http://127.0.0.1:${server.localPort}", apiKey = "test", modelId = "test",
                        window = listOf(SessionMessage(MsgRole.User, "计算2+3")), systemPrompt = "测试",
                        reasoningWire = "", maxTokens = 64, proxyUrl = "", registerCall = {},
                        onStatus = { if (disableBeforeExecution) Store.config.calculatorEnabled = false },
                        onReasoning = {}, onContent = { answer.append(it) }, onUsage = {}
                    )
                }
                val captured = requests.get(10, TimeUnit.SECONDS)
                assertEquals(!disabled, captured[0].has("tools"))
                assertEquals(!(disabled || disableBeforeExecution), captured[1].has("tools"))
                val messages = captured[1].getJSONArray("messages")
                assertEquals("计算2+3", messages.getJSONObject(1).getString("content"))
                assertEquals("call_1", messages.getJSONObject(2).getJSONArray("tool_calls").getJSONObject(0).getString("id"))
                val resultMessage = messages.getJSONObject(3)
                assertEquals("tool", resultMessage.getString("role"))
                assertEquals("call_1", resultMessage.getString("tool_call_id"))
                val result = JSONObject(resultMessage.getString("content"))
                if (disabled || disableBeforeExecution) assertTrue(result.getString("error").contains("当前已禁用"))
                else assertEquals("5", result.getString("result"))
                assertEquals("完成", answer.toString())
            } finally {
                Store.config = previous
                executor.shutdownNow()
            }
        }
    }
}
