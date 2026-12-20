package com.example.myai

import com.example.myai.term.HttpTerm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 终端 --text 模式的正文提取：只挑 content，思考/心跳/坏数据一律不当正文。 */
class HttpTermTest {

    @Test
    fun sseDeltaContentBecomesBody() {
        assertEquals(
            "你",
            HttpTerm.contentOf("""data: {"choices":[{"index":0,"delta":{"content":"你"}}]}""")
        )
    }

    @Test
    fun reasoningOnlyChunkIsNotBody() {
        assertNull(HttpTerm.contentOf("""data: {"choices":[{"delta":{"reasoning_content":"先想想"}}]}"""))
    }

    @Test
    fun doneAndHeartbeatAndGarbageIgnored() {
        assertNull(HttpTerm.contentOf("data: [DONE]"))
        assertNull(HttpTerm.contentOf(": keep-alive"))
        assertNull(HttpTerm.contentOf(""))
        assertNull(HttpTerm.contentOf("data: {坏 JSON"))
        assertNull(HttpTerm.contentOf("普通文本行"))
    }

    @Test
    fun nonStreamJsonMessageContent() {
        assertEquals(
            "完整答案",
            HttpTerm.contentOf("""{"choices":[{"message":{"content":"完整答案"}}]}""")
        )
    }

    @Test
    fun flatContentFieldAlsoWorks() {
        assertEquals("扁平正文", HttpTerm.contentOf("""{"content":"扁平正文"}"""))
    }

    @Test
    fun apiErrorSurfacesMessage() {
        assertEquals("⚠ 密钥不对", HttpTerm.contentOf("""{"error":{"message":"密钥不对","type":"auth"}}"""))
    }
}
