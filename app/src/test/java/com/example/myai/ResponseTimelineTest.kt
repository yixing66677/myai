package com.example.myai

import com.example.myai.data.ResponseBlock
import com.example.myai.data.ResponseTimeline
import org.junit.Assert.*
import org.junit.Test

class ResponseTimelineTest {
    @Test fun continuousReasoningDoesNotSplit() {
        val timeline = ResponseTimeline()
        timeline.append("reasoning", "先思考")
        timeline.append("reasoning", "\n再思考")
        assertEquals(1, timeline.snapshot().size)
        assertEquals("先思考\n再思考", timeline.snapshot().single().text)
    }

    @Test fun interleavedRecordsKeepOrderAndIdentity() {
        val timeline = ResponseTimeline()
        timeline.append("reasoning", "分析")
        timeline.append("text", "开始计算")
        val tool = ResponseBlock(id = "call1", kind = "tool", name = "calculator", arguments = "{}")
        timeline.tool(tool)
        val running = timeline.snapshot()
        timeline.tool(tool.copy(status = "completed", result = "5"))
        timeline.append("reasoning", "检查结果")
        timeline.append("text", "结果是5")
        timeline.finish()
        val blocks = timeline.snapshot()
        assertEquals(listOf("reasoning", "text", "tool", "reasoning", "text"), blocks.map { it.kind })
        assertEquals(running[2].id, blocks[2].id)
        assertEquals("running", running[2].status)
        assertEquals("completed", blocks[2].status)
        assertEquals("5", blocks[2].result)
        assertTrue(blocks.all { it.status == "completed" })
    }

    @Test fun cancellationClosesOnlyActiveRecords() {
        val timeline = ResponseTimeline()
        timeline.append("text", "正在计算")
        timeline.tool(ResponseBlock(id = "1", kind = "tool"))
        timeline.finish("cancelled")
        assertEquals("completed", timeline.snapshot()[0].status)
        assertEquals("cancelled", timeline.snapshot()[1].status)
    }

    @Test fun failedAndDisabledToolsRetainTheirResults() {
        for (status in listOf("failed", "disabled")) {
            val timeline = ResponseTimeline()
            val tool = ResponseBlock(id = "1", kind = "tool")
            timeline.tool(tool)
            timeline.tool(tool.copy(status = status, result = "原因"))
            timeline.append("text", "无法使用工具")
            timeline.finish()
            assertEquals(status, timeline.snapshot()[0].status)
            assertEquals("原因", timeline.snapshot()[0].result)
        }
    }
}
