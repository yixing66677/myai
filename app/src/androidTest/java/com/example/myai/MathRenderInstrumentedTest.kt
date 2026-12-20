package com.example.myai

import android.text.Spanned
import android.text.style.DynamicDrawableSpan
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.myai.ui.Markdown
import com.example.myai.ui.MathRenderer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 真机验证 jlatexmath 是否成功初始化字体并产出非空位图（方案 A 的关键前提）。 */
@RunWith(AndroidJUnit4::class)
class MathRenderInstrumentedTest {

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun inlineFormulaProducesBitmap() {
        val d = MathRenderer.drawable(ctx, "a^2+b^2=c^2", false, 0xFF000000.toInt(), 48f)
        assertNotNull("行内公式应渲染成功（字体未初始化则返回 null）", d)
        assertTrue("位图宽度应大于 0", (d!!.intrinsicWidth) > 0 && d.intrinsicHeight > 0)
    }

    @Test fun fractionAndRootProduceBitmap() {
        val d = MathRenderer.drawable(ctx, "\\frac{-b\\pm\\sqrt{b^2-4ac}}{2a}", true, 0xFF222222.toInt(), 54f)
        assertNotNull("分式/根号应渲染成功", d)
        assertTrue("分式应明显有宽度", (d!!.intrinsicWidth) > 60)
    }

    @Test fun blankLatexReturnsNull() {
        assertNull(MathRenderer.drawable(ctx, "   ", false, 0xFF000000.toInt(), 48f))
    }

    @Test fun brokenLatexDoesNotCrash() {
        // 非法 LaTeX 不应抛异常（内部已捕获），返回 null 或对象都可接受。
        MathRenderer.drawable(ctx, "\\frac{1}{", false, 0xFF000000.toInt(), 48f)
    }

    /** 回归修复①：超宽公式必须按可用宽度等比缩小到放得下，杜绝凸出气泡。 */
    @Test fun wideFormulaScaledToFitWidth() {
        val maxW = 400
        val d = MathRenderer.drawable(
            ctx, "\\frac{a+b+c+d+e+f+g+h+i+j+k+l+m+n+o+p+q}{x}", true, 0xFF000000.toInt(), 48f, maxW
        )
        assertNotNull(d)
        assertTrue("缩放后宽度应 ≤ 可用宽（实际 ${d!!.intrinsicWidth} ≤ $maxW）", d.intrinsicWidth <= maxW)
        assertTrue("高度应随宽度同比缩小（仍 > 0）", d.intrinsicHeight > 0)
    }

    /** 回归修复②：复制文本应保留原始 LaTeX 源码而非 U+FFFC 占位符，且图片 span 仍覆盖在源码上。 */
    @Test fun copyKeepsLatexSourceNotPlaceholder() {
        val resolver = { latex: String, block: Boolean ->
            MathRenderer.drawable(ctx, latex, block, 0xFF000000.toInt(), 48f, 900)
        }
        val out = Markdown.render("已知 \$\$a=b+c\$\$ 与行内 \$x^2\$ 结束", resolver)
        val s = out.toString()
        assertFalse("不应再出现占位符 ￼", s.contains('￼'))
        assertTrue("复制应保留独立公式源码", s.contains("\$\$a=b+c\$\$"))
        assertTrue("复制应保留行内公式源码", s.contains("\$x^2\$"))
        // 源码区段上仍挂着图片 span → 视觉上仍是排版图片。
        val spans = (out as Spanned).getSpans(0, out.length, DynamicDrawableSpan::class.java)
        assertTrue("应至少挂上两个公式图片 span", spans.size >= 2)
    }
}
