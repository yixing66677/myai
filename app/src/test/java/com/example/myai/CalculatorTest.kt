package com.example.myai

import com.example.myai.net.Calculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CalculatorTest {
    private fun evaluates(expected: String, expression: String) {
        assertEquals(expression, expected, Calculator.evaluate(expression))
    }

    private fun rejects(expression: String) {
        assertThrows(expression, IllegalArgumentException::class.java) {
            Calculator.evaluate(expression)
        }
    }

    @Test fun arithmeticPrecedenceAndAssociativity() {
        evaluates("14", "2+3*4")
        evaluates("5", "20/2/2")
        evaluates("3", "8-3-2")
        evaluates("512", "2^3^2")
        evaluates("18", "2*3^2")
        evaluates("3", "7%4*2-3")
    }

    @Test fun decimalPrecisionAndFormatting() {
        evaluates("0.3", "0.1+0.2")
        evaluates("0.02", "0.1*0.2")
        evaluates("0.3333333333333333333333333333333333", "1/3")
        evaluates("1.234567890123456789012345678901234", "1.2345678901234567890123456789012344")
        evaluates("101.25", "1e2+1.25E+0")
        evaluates("0.001", "1E-3")
        evaluates("1.5", ".5+1.")
        evaluates("2", "2.0000")
        evaluates("0", "-0.00")
    }

    @Test fun parenthesesAndUnarySigns() {
        evaluates("20", "(2+3)*4")
        evaluates("21", " (1 + (2*3)) * 3 \n")
        evaluates("-4", "-2^2")
        evaluates("4", "(-2)^2")
        evaluates("0.25", "2^-2")
        evaluates("-0.25", "-2^-2")
        evaluates("0.0625", "2^-2^2")
        evaluates("5", "2--3")
        evaluates("2", "--+2")
        evaluates("-1", "-7%3")
    }

    @Test fun divisionAndRemainderByZero() {
        listOf("1/0", "0/0", "1/(2-2)", "1%0", "0^-1").forEach(::rejects)
    }

    @Test fun invalidTokensAndGrammar() {
        listOf("", "  ", ".", "1e", "1e+", "1e-", "1..2", "1 2", "1e 2",
            "()", "(1+2", "1+2)", "2(3)", "1+", "*2", "2^^3", "2**3",
            "System.exit(0)", "NaN", "Infinity", "1;2", "0x10",
            "1,2", "2&3", "１+２", "1\u0000").forEach(::rejects)
    }

    @Test fun functionsAndConstants() {
        evaluates("2", "sqrt(4)")
        evaluates("120", "5!")
        evaluates("120", "factorial(5)")
        evaluates("9316", "comb(137,2)")
        evaluates("9316", "C(137,2)")
        evaluates("18632", "perm(137,2)")
        evaluates("2", "gcd(8,6)")
        evaluates("24", "lcm(8,6)")
        evaluates("3", "max(1,3,2)")
        evaluates("1", "min(1,3,2)")
        evaluates("3", "round(2.5)")
        evaluates("2", "floor(2.9)")
        evaluates("3", "ceil(2.1)")
        evaluates("2.5", "abs(-2.5)")
        evaluates("-1", "sign(-7)")
        evaluates("0", "pi-pi")
        listOf("2pi", "sqrt(-1)", "asin(2)", "log(0)", "1+divisors(6)", "sqrt", "foo(1)", "1+2)").forEach(::rejects)
    }

    @Test fun numberTheoryReturnsText() {
        evaluates("1, 2, 1013, 2026", "divisors(2026)")
        evaluates("2 × 1013", "factors(2026)")
        evaluates("true", "isprime(2027)")
        evaluates("false", "isprime(2026)")
        evaluates("x1 = 2, x2 = 1", "solve_quadratic(1, -3, 2)")
        evaluates("2100", "sum_arithmetic_sequence(91, 15, 7)")
        evaluates("0", "sum_geometric_sequence(3, 0, 2)")
        evaluates("9", "sum_geometric_sequence(3, 2, 2)")
    }

    @Test fun integerExponentLimits() {
        evaluates("1", "1^1000")
        evaluates("1", "1^-1000")
        evaluates("8", "2^3.0")
        evaluates("1", "0^0")
        listOf("2^0.5", "1^1001", "1^-1001", "2^2147483648").forEach(::rejects)
    }

    @Test fun lengthLimits() {
        evaluates("1", "1" + " ".repeat(2047))
        rejects("1" + " ".repeat(2048))
        // Long left-associative sequences use loops, not unbounded recursion.
        evaluates("1000", List(1000) { "1" }.joinToString("+"))
    }

    @Test fun nestingAndRecursionLimits() {
        evaluates("1", "(".repeat(20) + "1" + ")".repeat(20))
        rejects("(".repeat(100) + "1" + ")".repeat(100))
        rejects("-".repeat(100) + "1")
        rejects(List(100) { "1" }.joinToString("^"))
    }

    @Test fun numericMagnitudeLimits() {
        evaluates("1", "1e4096/1e4096")
        listOf("1e4097", "1e-4097", "1e999999999999999999999",
            "1e4096*10", "1e-4096/10", "(1e100)^1000",
            "(1e-100)^1000").forEach(::rejects)
    }
}
