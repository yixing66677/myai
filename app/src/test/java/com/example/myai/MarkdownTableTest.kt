package com.example.myai

import com.example.myai.ui.Markdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * 模型输出的表格格式五花八门，这里把常见变形都钉成用例，
 * 保证只有“一眼看过去就是表格”的结构会被渲染成表格，其余不误伤。
 */
class MarkdownTableTest {

    private fun tables(text: String) = Markdown.parseSegments(text).filter { it.table != null }.map { it.table!! }

    @Test
    fun standardTable() {
        val t = tables(
            """
            | 名称 | 数量 |
            | --- | --- |
            | 苹果 | 3 |
            | 梨 | 5 |
            """.trimIndent()
        )
        assertEquals(1, t.size)
        assertEquals(listOf("名称", "数量"), t[0].header)
        assertEquals(2, t[0].rows.size)
        assertEquals(listOf("苹果", "3"), t[0].rows[0])
    }

    @Test
    fun fullWidthPipeAndDash() {
        val t = tables(
            """
            ｜ 名称 ｜ 数量 ｜
            ｜ ——— ｜ ——— ｜
            ｜ 苹果 ｜ 3 ｜
            """.trimIndent()
        )
        assertEquals(1, t.size)
        assertEquals(listOf("名称", "数量"), t[0].header)
        assertEquals(listOf("苹果", "3"), t[0].rows[0])
    }

    @Test
    fun singleDashSeparator() {
        val t = tables("| a | b |\n|-|-|\n| 1 | 2 |")
        assertEquals(1, t.size)
        assertEquals(listOf("1", "2"), t[0].rows[0])
    }

    @Test
    fun missingSeparatorRow() {
        val t = tables("| a | b |\n| 1 | 2 |\n| 3 | 4 |")
        assertEquals(1, t.size)
        assertEquals(listOf("a", "b"), t[0].header)
        assertEquals(2, t[0].rows.size)
    }

    @Test
    fun headerAndSeparatorColumnMismatch() {
        val t = tables("| a | b | c |\n| --- | --- |\n| 1 | 2 | 3 |")
        assertEquals(1, t.size)
        assertEquals(3, t[0].header.size)
        assertEquals(listOf("1", "2", "3"), t[0].rows[0])
    }

    @Test
    fun blankLineBetweenHeaderAndSeparator() {
        val t = tables("| a | b |\n\n| --- | --- |\n| 1 | 2 |")
        assertEquals(1, t.size)
        assertEquals(listOf("1", "2"), t[0].rows[0])
    }

    @Test
    fun listAndQuotePrefix() {
        val t = tables("- | a | b |\n  | --- | --- |\n  | 1 | 2 |")
        assertEquals(1, t.size)
        assertEquals(listOf("a", "b"), t[0].header)
    }

    @Test
    fun tableSurroundedByText() {
        val segs = Markdown.parseSegments("表格如下：\n\n| a | b |\n| --- | --- |\n| 1 | 2 |\n\n以上。")
        val t = segs.filter { it.table != null }
        assertEquals(1, t.size)
        assertNotNull(segmentsText(segs).contains("表格如下"))
    }

    @Test
    fun plainPipeTextIsNotTable() {
        // 只有一行带竖线、没有对齐的第二行，不能当表格
        val t = tables("价格是 3 | 5 元")
        assertEquals(0, t.size)
    }

    @Test
    fun widerRowExpandsColumns() {
        // 模型把多个字段挤在同一行时，列数按最宽行撑开，后面的内容不能被表头截掉
        val raw = """
            | # | 事件 | 区域 | 内容 |
            | --- | --- | --- | --- |
            | 01 | A | X | Y |
            | 03 | B | — | -- || | "C" | 亚 | 内容:z |
        """.trimIndent()
        val t = tables(raw)
        assertEquals(1, t.size)
        assertEquals(9, t[0].header.size)
        assertEquals("内容:z", t[0].rows[1][8])
    }

    @Test
    fun realBrokenTableFromDevice() {
        // 从真机 sessions.json 里抓的原始回复，逐字复制（行尾两个空格也保留）：
        // 表头没有首竖线、分隔行比表头少一列、03 那行多出一列、中间还夹着只剩一根竖线的碎行。
        val raw = "好的，为您列出10个引人入胜的世界未解之谜：\n" +
            "---\n" +
            "  # | 神秘事件/未解之谜 | 所属区域 | 主要未知内容 |\n" +
            "  |--|----------------|-------------|\n" +
            "  | 01 | 秦始皇陵的\"地书之谜\" | · **位置**:中国四川  \n" +
            "  | | | · *主要内容*:中国最著名的秘密遗址/未解释  \n" +
            "  | | | · **地点**:陕西省临潼区的秦墓  \n" +
            "  | | | - **相关人物**:项羽,张良等  \n" +
            "  | 02 | 玛雅神庙\"圣城失踪案\" | **北美洲** | Maya, Maya, Maya  \n" +
            "  | 03 | 麦加\"光年奇迹\" | — | -- | \"阿拉伯大冒险\"——古罗马皇帝  \n" +
            "  | \n" +
            "  | | \"西伯利亚冰原迷\" | 亚 | *内容*:不明生物/信号  \n" +
            "  | | \n" +
            "此图可搜索更多未解之谜| — |\n" +
            "  [🔍点击此处可获取完整列表](#)\n"

        val t = tables(raw)
        assertEquals(1, t.size)
        // 表头 4 列、分隔行 3 列、03 那行 5 列 → 按整段最宽的 5 列展开
        assertEquals(5, t[0].header.size)
        // 数据行到 03 为止（01 + 3 行续行 + 02 + 03）：下一行是只剩一根竖线的碎行，表格在此结束
        assertEquals(6, t[0].rows.size)
        assertEquals("01", t[0].rows[0][0])
        assertEquals("03", t[0].rows[5][0])
    }

    private fun segmentsText(segs: List<com.example.myai.ui.Segment>) = segs.joinToString("\n") { it.text }
}