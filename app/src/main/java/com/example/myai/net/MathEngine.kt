package com.example.myai.net

/**
 * 计算器统一入口：先用 [Calculator] 的精确数值快路（34 位十进制、固定函数集、安全语法），
 * 失败再回落到 [SymbolicMath]（Symja 符号引擎：代数/微积分/方程/矩阵/含变量式子/一般幂）。
 * 这样既保证既有数值行为与格式零回归，又把能力扩展到「全能」。两者都失败时抛出数值引擎的
 * 原始错误——它对纯数字输入更贴近用户直觉。
 */
object MathEngine {
    fun evaluate(expression: String): String = try {
        Calculator.evaluate(expression)
    } catch (numericError: Exception) {
        try {
            SymbolicMath.evaluate(expression)
        } catch (symError: Exception) {
            throw numericError
        }
    }
}
