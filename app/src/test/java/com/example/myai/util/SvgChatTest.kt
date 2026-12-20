package com.example.myai.util

import com.example.myai.ui.Markdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 聊天 SVG 支持的回归测试：样本取自设备上 Unlimited-SVG 的真实输出（无壳片段），
 * 外加一份标准 SVG。覆盖「补壳 / viewBox 估算 / XML 合法 / Markdown 切段」。
 * 注意：AndroidSVG 解析依赖 android.util.Xml，JVM 测试里跑不了，这里改用 JDK 的 XML 解析校验合法性。
 */
class SvgChatTest {

    private fun load(name: String): String =
        javaClass.getResourceAsStream("/svg_samples/$name.txt")!!.bufferedReader().readText()

    private fun assertWellFormed(label: String, xml: String) {
        DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
            .let { assertEquals(label, "svg", it.documentElement.tagName) }
    }

    @Test
    fun noShellFragmentIsRecognizedAndPatched() {
        for (name in listOf("sample1", "sample2")) {
            val raw = load(name).trim()
            assertTrue("$name 应被识别为 SVG", SvgChat.looksLikeSvg(raw))
            assertTrue("$name 原文本不该有根标签", !raw.startsWith("<svg"))

            val xml = SvgChat.normalizeXml(raw)
            assertNotNull("$name 应能补壳", xml)
            xml!!
            assertTrue("$name 缺 xmlns", xml.contains("xmlns=\"http://www.w3.org/2000/svg\""))
            assertTrue("$name 缺 viewBox", xml.contains("viewBox="))
            assertTrue("$name 应以根标签开头", xml.trimStart().startsWith("<svg"))
            assertTrue("$name 应以闭合收尾", xml.trimEnd().endsWith("</svg>"))
            assertWellFormed(name, xml)

            // 1024 画布的模型输出，估算出来的 viewBox 不该退回 340x120 那种小尺寸。
            val vb = Regex("viewBox=\"([^\"]+)\"").find(xml)!!.groupValues[1]
            val nums = vb.trim().split(Regex("[, ]+")).map { it.toDouble() }
            assertEquals("$name viewBox 应是 4 个数", 4, nums.size)
            assertTrue("$name viewBox 宽度应 ≥ 900（实测输出坐标都在 1024 画布内），实际 $vb", nums[2] >= 900.0)
            assertTrue("$name viewBox 应是方形（实测坐标无负值）", nums[0] == 0.0 && nums[1] == 0.0)
        }
    }

    @Test
    fun standardSvgKeepsItsOwnViewBox() {
        val raw = load("sample0_standard").trim()
        assertTrue(SvgChat.looksLikeSvg(raw))
        val xml = SvgChat.normalizeXml(raw)!!
        assertWellFormed("standard", xml)
        // 标准 SVG 的 viewBox 不应被改写（SvgSanitizer 只做数值规范化）。
        assertTrue(xml, xml.contains("viewBox=\"0.0 0.0 200.0 100.0\""))
        // 补壳不该给已有根标签的文档重复塞根。
        assertEquals(1, Regex("<svg\\b", RegexOption.IGNORE_CASE).findAll(xml).count())
    }

    @Test
    fun truncatedFragmentIsRejectedByNormalize() {
        // 输出被截断（缺收尾标签）时 normalizeXml 仍会补 </svg>，但 XML 本身不合法——
        // 运行时由 normalize 的解析自检兜住，这里只确认补壳不会把明显残缺的文本当成合法 SVG。
        val broken = "<g id=\"x\"><rect x=\"0\" y=\"0\" width=\"40\" height=\"40\"></g>"
        val xml = SvgChat.normalizeXml(broken)
        val ok = runCatching {
            DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(ByteArrayInputStream(xml!!.toByteArray(Charsets.UTF_8)))
        }.isSuccess
        assertTrue("残缺片段应被判定为不合法 XML，交给运行时自检回退源码", !ok)
    }

    @Test
    fun markdownSplitsNakedSvgIntoSvgCodeSegment() {
        val text = "帮你画好了：\n<g id=\"background\">\n  <rect x=\"0\" y=\"0\" width=\"64\" height=\"64\"/>\n</g>\n</svg>\n就这样。"
        val segs = Markdown.parseSegments(text)
        val code = segs.filter { it.isCode }
        assertEquals(1, code.size)
        assertEquals("svg", code[0].lang)
        assertTrue(code[0].text.startsWith("<g"))
        assertTrue(code[0].text.endsWith("</svg>"))
        // 前后的说明文字仍是文本段，不被吞掉。
        assertTrue(segs.first().let { !it.isCode && it.text.contains("帮你画好了") })
        assertTrue(segs.last().let { !it.isCode && it.text.contains("就这样") })
    }

    @Test
    fun markdownKeepsPlainTextWithoutSvgUntouched() {
        val text = "今天的重点是 <b>bold</b> 这种标签，不是图形。\n第二行。"
        val segs = Markdown.parseSegments(text)
        assertTrue("没有 </svg> 收尾的段落不该被当成 SVG 代码段", segs.none { it.isCode })
    }

    @Test
    fun fencedSvgBlockStaysOneSegment() {
        val text = "```svg\n<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10 10\"><rect width=\"10\" height=\"10\"/></svg>\n```"
        val segs = Markdown.parseSegments(text)
        assertEquals(1, segs.size)
        assertTrue(segs[0].isCode)
        assertEquals("svg", segs[0].lang)
    }
}
