package com.example.myai

import com.example.myai.ui.Markdown
import com.example.myai.ui.Segment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 公式一律内嵌在同一个文本段里（不再拆成独立段/横向滚动容器）——
 * 以保证整条 AI 回复可在单个 TextView 内跨行连续选择文本。
 * 这里只验证 parseSegments 的分段行为（纯函数，无需设备）：非代码文本不被公式割裂。
 */
class MarkdownMathSegmentTest {

    private fun parse(text: String): List<Segment> = Markdown.parseSegments(text)

    @Test fun standaloneInlineStaysInOneTextSegment() {
        val segs = parse("1. \$x^2 + y\$")
        assertEquals("整行公式不再拆段，仍是一个文本段", 1, segs.size)
        assertFalse(segs[0].isCode)
        assertNull(segs[0].table)
        assertEquals("1. \$x^2 + y\$", segs[0].text)
    }

    @Test fun sameLineDisplayStaysInOneTextSegment() {
        val segs = parse("\$\$a=b\$\$")
        assertEquals(1, segs.size)
        assertEquals("\$\$a=b\$\$", segs[0].text)
    }

    @Test fun multiLineDisplayStaysInOneTextSegment() {
        val segs = parse("说明：\n\$\$\nx=y+1\n\$\$\n结论")
        // 跨行块级公式也保留在原本文本段内，绝不把回复切成多段
        assertEquals(1, segs.size)
        assertTrueContains(segs[0].text, "x=y+1")
        assertTrueContains(segs[0].text, "说明")
        assertTrueContains(segs[0].text, "结论")
    }

    @Test fun mathInsideProseStaysInlineText() {
        val segs = parse("已知 \$a=1\$ 求 \$b\$")
        assertEquals(1, segs.size)
        assertTrueContains(segs[0].text, "\$a=1\$")
    }

    @Test fun plainTextUnchanged() {
        val segs = parse("普通段落，没有公式。")
        assertEquals(1, segs.size)
        assertEquals("普通段落，没有公式。", segs[0].text)
    }

    @Test fun displayMathEmbeddedInProseNotSplit() {
        // 夹在文字里的 $$…$$ 不再被抽出成独立段——保持整段连续，公式走行内图片 span。
        val segs = parse("4. 等差数列总和：\$\$Sum=\\frac{15}{2}\$\$")
        assertEquals(1, segs.size)
        assertTrueContains(segs[0].text, "等差数列总和")
        assertTrueContains(segs[0].text, "\\frac{15}{2}")
    }

    @Test fun codeBlockStillSeparate() {
        // 真代码围栏仍应拆成代码段（与公式无关，回归保护）
        val segs = parse("前文\n```kotlin\nval x = 1\n```\n后文")
        assertTrueContains(segs.joinToString("|") { it.text }, "val x = 1")
        assertEquals(true, segs.any { it.isCode })
    }

    private fun assertTrueContains(haystack: String, needle: String) {
        org.junit.Assert.assertTrue("expected to contain <$needle> but was <$haystack>", haystack.contains(needle))
    }
}
