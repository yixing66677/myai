package com.example.myai

import com.example.myai.net.MathEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * 验证「Calculator 精确数值快路 + Symja 符号兜底」的整体契约：
 * 既有数值行为不得回归，符号能力可用，且对模型输入不执行任何主机代码。
 * 字符串断言基于 matheclipse-core 3.0.0 的实测输出格式。
 */
class MathEngineTest {
    private fun evaluates(expected: String, expression: String) =
        assertEquals(expression, expected, MathEngine.evaluate(expression))

    @Test fun numericFastPathUnchangedBySymja() {
        // 这些 Calculator 能精确处理，必须走数值路径，不能被 Symja 的分数/浮点格式取代。
        evaluates("14", "2+3*4")
        evaluates("0.3", "0.1+0.2")
        evaluates("0.3333333333333333333333333333333333", "1/3")
        evaluates("120", "5!")
        evaluates("9316", "comb(137,2)")
        evaluates("1, 2, 1013, 2026", "divisors(2026)")
    }

    @Test fun symbolicCapabilities() {
        // Calculator 处理不了 → 自动落到 Symja。
        evaluates("2*x*Cos(x^2)", "D(Sin(x^2), x)")
        evaluates("Log(x)", "Integrate(1/x, x)")
        evaluates("1/3", "Integrate(x^2, {x,0,1})")
        evaluates("{{x->1},{x->2}}", "Solve(x^2-3*x+2==0, x)")
        evaluates("(-1+x)*(1+x)", "Factor(x^2-1)")
        evaluates("1+x", "Simplify((x^2-1)/(x-1))")
        evaluates("-2", "Det({{1,2},{3,4}})")
    }

    @Test fun generalPowersAndExactFractions() {
        // 数值引擎只允许整数幂，且 1/3+1/6 仍走精确小数；2^0.5 必须靠符号引擎。
        evaluates("0.5", "1/3+1/6")
        evaluates("1.41421", "2^0.5")
        evaluates("5050", "Sum(k, {k,1,100})")
        evaluates("3628800", "Product(k, {k,1,10})")
    }

    @Test fun finiteSumProductResolve() {
        // Sum/Product 依赖 Guava 的 -jre 变体；构建脚本里那条 ComponentMetadataRule 失效时这里会抛
        // “NonSerializableMemoizingSupplier does not implement Supplier”。能算出定值即证明修复生效。
        evaluates("5050", "Sum(k,{k,1,100})")
        evaluates("1023", "Sum(2^k,{k,0,9})")
    }

    @Test fun safetyDoesNotExecuteHostCode() {
        // Symja 是纯数学 CAS：System.exit(0) 只是一个未定义符号，绝不允许真的退出 JVM。
        // 断言它正常返回（不抛、不退出进程）即可。
        val result = MathEngine.evaluate("System.exit(0)")
        assertEquals("system.Null", result)
    }

    @Test fun trulyInvalidStillRejected() {
        // 两个引擎都失败时，应抛出异常给上层转成 error，而不是静默返回垃圾。
        assertThrows(IllegalArgumentException::class.java) { MathEngine.evaluate("") }
        assertThrows(IllegalArgumentException::class.java) { MathEngine.evaluate("1+2)") }
    }
}
