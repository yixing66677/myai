package com.example.myai

import com.example.myai.util.TtsChunker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 流式朗读切句逻辑的回归测试：断点口径错了会导致「一句一顿」或「整段憋着不读」。 */
class TtsChunkerTest {

    @Test
    fun chinesePeriodIsHardBreak() {
        // 你好。世界 → 断在句号之后
        assertEquals(3, TtsChunker.findBreak("你好。世界", 0, 0, 0))
    }

    @Test
    fun newlineIsHardBreak() {
        assertEquals(4, TtsChunker.findBreak("第一行\n第二行", 0, 0, 0))
    }

    @Test
    fun commaBreaksWhenFirstSentence() {
        // 首句宽口径：minLen=0 时逗号也切，保证尽快出声
        assertEquals(3, TtsChunker.findBreak("你好，世界", 0, 0, 0))
    }

    @Test
    fun commaIgnoredWhenTooShort() {
        // 后续句子要求攒够 minLen，避免「好的，」这种碎句单独成句
        assertEquals(-1, TtsChunker.findBreak("你好，世界", 0, 0, 10))
    }

    @Test
    fun commaBreaksOnceLongEnough() {
        // 十个字之后遇到逗号，切
        assertEquals(11, TtsChunker.findBreak("一二三四五六七八九十，好", 0, 0, 10))
    }

    @Test
    fun decimalPointIsNotBreak() {
        // 3.14 的小数点后面不是空白，不能切
        assertEquals(-1, TtsChunker.findBreak("圆周率3.14很好", 0, 0, 0))
    }

    @Test
    fun englishPeriodFollowedBySpaceIsBreak() {
        assertEquals(6, TtsChunker.findBreak("Hello. World", 0, 0, 0))
    }

    @Test
    fun scanFromOffsetRespectsSentenceStart() {
        // from 因空扫优化前移后，软断点长度仍按 segStart 算
        val text = "一二三四五六七八九十，好"
        assertEquals(11, TtsChunker.findBreak(text, 5, 0, 10))
    }

    @Test
    fun noBreakReturnsMinusOne() {
        assertEquals(-1, TtsChunker.findBreak("没有任何标点的一段话", 0, 0, 0))
    }

    @Test
    fun codeFenceDetected() {
        assertTrue(TtsChunker.inCodeBlock("```\nabc", 6))
        assertFalse(TtsChunker.inCodeBlock("abc", 3))
        // 闭合之后回到正文
        assertFalse(TtsChunker.inCodeBlock("```\nx\n```\n正文", 12))
    }

    @Test
    fun cleanStripsMarkdown() {
        assertEquals("粗体", TtsChunker.clean("**粗体**"))
        assertEquals("链接", TtsChunker.clean("[链接](http://example.com)"))
        assertEquals("，代码省略。", TtsChunker.clean("```\nval a = 1\n```"))
    }
}