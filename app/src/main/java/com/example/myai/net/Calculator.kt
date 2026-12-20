package com.example.myai.net

import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode

/**
 * 安全数学求值器。在原有精确十进制四则运算（+ - * / % ^、括号、科学计数法）之上，
 * 增加函数调用、常量与数论/方程/数列辅助。超越函数用 double 计算并按 15 位有效数字返回，
 * 其余尽量走 BigDecimal/BigInteger 精确路径。不接受赋值、点号成员、未知标识符等可执行代码。
 */
object Calculator {
    private val context = MathContext.DECIMAL128
    private val transcendental = MathContext(15)
    private const val MAX_LENGTH = 2048
    private const val MAX_DEPTH = 64
    private const val MAX_POWER = 1000
    // Bound both scale and decimal order, including intermediate values.
    private const val MAX_MAGNITUDE = 4096
    // 数论函数（约数/质因数/判素）试除上限，避免大数卡住。
    private const val NT_MAX = 1_000_000_000_000L
    private const val FACTORIAL_MAX = 10_000L

    /** 求值结果：要么是数值，要么是多值文本（约数列表、方程根等）。 */
    private sealed interface Val {
        data class Num(val v: BigDecimal) : Val
        data class Text(val s: String) : Val
    }

    /** Returns a plain decimal without redundant trailing zeros, or the multi-value text. '%' is remainder. */
    fun evaluate(expression: String): String {
        require(expression.length <= MAX_LENGTH) { "Expression is too long" }
        try {
            return when (val value = Parser(expression).parse()) {
                is Val.Num -> if (value.v.signum() == 0) "0" else value.v.stripTrailingZeros().toPlainString()
                is Val.Text -> value.s
            }
        } catch (error: ArithmeticException) {
            throw IllegalArgumentException("Invalid arithmetic or numeric limit exceeded", error)
        }
    }

    private fun bounded(value: BigDecimal): BigDecimal {
        val normalized = value.stripTrailingZeros()
        val order = normalized.precision().toLong() - normalized.scale().toLong() - 1
        require(normalized.scale().toLong() in -MAX_MAGNITUDE.toLong()..MAX_MAGNITUDE.toLong() &&
            (normalized.signum() == 0 || order in -MAX_MAGNITUDE.toLong()..MAX_MAGNITUDE.toLong())) {
            "Numeric magnitude exceeds limit"
        }
        return normalized
    }

    private fun num(value: BigDecimal): Val = Val.Num(bounded(value))

    private fun num(x: Double): Val {
        require(!x.isNaN() && !x.isInfinite()) { "结果超出数值范围或不是有限数" }
        return Val.Num(bounded(BigDecimal(x, transcendental)))
    }

    private fun factorialValue(v: BigDecimal): BigDecimal {
        val n = v.toBigIntegerExact()
        require(n.signum() >= 0) { "阶乘需要非负整数" }
        require(n <= BigInteger.valueOf(FACTORIAL_MAX)) { "阶乘参数过大" }
        var result = BigInteger.ONE
        var i = BigInteger.ONE
        while (i <= n) {
            result = result.multiply(i)
            i = i.add(BigInteger.ONE)
        }
        return BigDecimal(result)
    }

    private fun combValue(n: BigDecimal, k: BigDecimal): BigDecimal {
        var nn = n.toBigIntegerExact()
        var kk = k.toBigIntegerExact()
        require(nn.signum() >= 0 && kk.signum() >= 0 && kk <= nn) { "组合数需要 0<=k<=n 的整数" }
        if (kk > nn - kk) kk = nn - kk
        var r = BigInteger.ONE
        var i = BigInteger.ZERO
        while (i < kk) {
            r = r.multiply(nn - i).div(i + BigInteger.ONE)
            i = i.add(BigInteger.ONE)
        }
        return BigDecimal(r)
    }

    private fun permValue(n: BigDecimal, k: BigDecimal): BigDecimal {
        val nn = n.toBigIntegerExact()
        val kk = k.toBigIntegerExact()
        require(nn.signum() >= 0 && kk.signum() >= 0 && kk <= nn) { "排列数需要 0<=k<=n 的整数" }
        var r = BigInteger.ONE
        var i = BigInteger.ZERO
        while (i < kk) {
            r = r.multiply(nn - i)
            i = i.add(BigInteger.ONE)
        }
        return BigDecimal(r)
    }

    private fun divisorsText(v: BigDecimal): String {
        val n = v.toBigIntegerExact().abs()
        require(n.signum() > 0) { "约数需要非零整数" }
        require(n <= BigInteger.valueOf(NT_MAX)) { "约数计算数值过大" }
        val small = ArrayList<Long>()
        val large = ArrayList<Long>()
        var i = 1L
        while (i * i <= n.longValueExact()) {
            if (n.mod(BigInteger.valueOf(i)).signum() == 0) {
                small.add(i)
                val q = n.longValueExact() / i
                if (q != i) large.add(q)
            }
            i++
        }
        val all = ArrayList<Long>()
        all.addAll(small)
        for (j in large.indices.reversed()) all.add(large[j])
        return all.joinToString(", ")
    }

    private fun factorsText(v: BigDecimal): String {
        var n = v.toBigIntegerExact().abs()
        require(n.signum() > 0) { "质因数需要非零整数" }
        require(n <= BigInteger.valueOf(NT_MAX)) { "质因数计算数值过大" }
        if (n == BigInteger.ONE) return "1"
        val parts = ArrayList<String>()
        var d = 2L
        while (BigInteger.valueOf(d) * BigInteger.valueOf(d) <= n) {
            while (n.mod(BigInteger.valueOf(d)).signum() == 0) {
                parts.add(d.toString())
                n = n.divide(BigInteger.valueOf(d))
            }
            d++
        }
        if (n > BigInteger.ONE) parts.add(n.toString())
        return parts.joinToString(" × ")
    }

    private fun isPrimeText(v: BigDecimal): String {
        val n = v.toBigIntegerExact()
        if (n < BigInteger.TWO) return "false"
        if (n.mod(BigInteger.TWO).signum() == 0) return if (n == BigInteger.TWO) "true" else "false"
        var d = 3L
        while (BigInteger.valueOf(d) * BigInteger.valueOf(d) <= n) {
            if (n.mod(BigInteger.valueOf(d)).signum() == 0) return "false"
            d += 2
        }
        return "true"
    }

    private fun quadraticText(a: Double, b: Double, c: Double): String {
        require(a != 0.0) { "solve_quadratic 的首项系数不能为 0" }
        val disc = b * b - 4 * a * c
        fun clean(x: Double): String =
            BigDecimal(x, transcendental).stripTrailingZeros().toPlainString()
        return when {
            disc > 0.0 -> {
                val sq = Math.sqrt(disc)
                val root1 = if (b >= 0) -0.5 * (b + sq) / a else -0.5 * (b - sq) / a
                val root2 = (c / a) / root1
                "x1 = ${clean(root1)}, x2 = ${clean(root2)}"
            }
            disc == 0.0 -> {
                val r = -b / (2 * a)
                "x1 = x2 = ${clean(r)}"
            }
            else -> {
                val re = -b / (2 * a)
                val im = Math.sqrt(-disc) / (2 * Math.abs(a))
                "x1 = ${clean(re)} + ${clean(im)}i, x2 = ${clean(re)} − ${clean(im)}i"
            }
        }
    }

    private class Parser(private val source: String) {
        private var position = 0
        private var depth = 0

        fun parse(): Val {
            val value = sum()
            skipWhitespace()
            require(position == source.length) { "Unexpected character at $position" }
            return value
        }

        private fun expectNum(v: Val): BigDecimal =
            (v as? Val.Num)?.v ?: throw IllegalArgumentException("多值结果不能作为子表达式参与运算")

        private fun sum(): Val {
            var value = product()
            while (true) {
                value = when {
                    take('+') -> num(expectNum(value).add(expectNum(product()), context))
                    take('-') -> num(expectNum(value).subtract(expectNum(product()), context))
                    else -> return value
                }
            }
        }

        private fun product(): Val {
            var value = unary()
            while (true) {
                value = when {
                    take('*') -> num(expectNum(value).multiply(expectNum(unary()), context))
                    take('/') -> {
                        val divisor = expectNum(unary())
                        require(divisor.signum() != 0) { "Division by zero" }
                        num(expectNum(value).divide(divisor, context))
                    }
                    take('%') -> {
                        val divisor = expectNum(unary())
                        require(divisor.signum() != 0) { "Remainder by zero" }
                        num(expectNum(value).remainder(divisor).round(context))
                    }
                    else -> return value
                }
            }
        }

        // unary -> ('+' | '-') unary | power
        // power -> primary ['!'] ['^' unary]: right associative and tighter than unary minus.
        private fun unary(): Val {
            require(depth < MAX_DEPTH) { "Expression is nested too deeply" }
            depth++
            try {
                return when {
                    take('+') -> unary()
                    take('-') -> Val.Num(expectNum(unary()).negate(context))
                    else -> power()
                }
            } finally {
                depth--
            }
        }

        private fun power(): Val {
            var base = primary()
            while (take('!')) base = Val.Num(factorialValue(expectNum(base)))
            if (!take('^')) return base
            val exponent = expectNum(unary()).intValueExact()
            require(exponent in -MAX_POWER..MAX_POWER) { "Integer exponent must be within +/-1000" }
            require(expectNum(base).signum() != 0 || exponent >= 0) { "Zero cannot have a negative exponent" }
            return num(expectNum(base).pow(exponent, context))
        }

        private fun primary(): Val {
            if (take('(')) {
                val value = sum()
                require(take(')')) { "Missing closing parenthesis at $position" }
                return value
            }
            skipWhitespace()
            if (position < source.length && (source[position].isLetter() || source[position] == '_')) {
                return identifier()
            }
            return Val.Num(number())
        }

        private fun identifier(): Val {
            val start = position
            val sb = StringBuilder()
            while (position < source.length && (source[position].isLetter() || source[position] == '_')) {
                sb.append(source[position++])
            }
            val id = sb.toString()
            skipWhitespace()
            if (position < source.length && source[position] == '(') {
                position++
                val args = ArrayList<Val>()
                if (!take(')')) {
                    args.add(sum())
                    while (take(',')) args.add(sum())
                    require(take(')')) { "Missing closing parenthesis at $position" }
                }
                return applyFunction(id, args)
            }
            return constant(id, start)
        }

        private fun constant(id: String, start: Int): Val {
            val v: BigDecimal? = when (id.lowercase()) {
                "pi" -> BigDecimal("3.14159265358979323846264338327950288419716939937510582097")
                "e" -> BigDecimal("2.71828182845904523536028747135266249775724709369995957496")
                "tau" -> BigDecimal("6.28318530717958647692528676655900576839433879875021164194")
                "phi" -> BigDecimal("1.618033988749894848204586834365638117720309179805762862135")
                else -> null
            }
            require(v != null) { "Unknown identifier '$id' at $start" }
            return Val.Num(bounded(v))
        }

        private fun number(): BigDecimal {
            skipWhitespace()
            val start = position
            var digits = 0
            while (isDigit()) {
                position++
                digits++
            }
            if (position < source.length && source[position] == '.') {
                position++
                while (isDigit()) {
                    position++
                    digits++
                }
            }
            require(digits > 0) { "Expected number at $start" }
            if (position < source.length && (source[position] == 'e' || source[position] == 'E')) {
                position++
                if (position < source.length && (source[position] == '+' || source[position] == '-')) {
                    position++
                }
                val exponentStart = position
                var exponent = 0
                while (isDigit()) {
                    exponent = exponent * 10 + (source[position] - '0')
                    require(exponent <= MAX_MAGNITUDE) { "Scientific exponent exceeds limit" }
                    position++
                }
                require(position > exponentStart) { "Missing scientific exponent" }
            }
            return bounded(BigDecimal(source.substring(start, position), context))
        }

        private fun isDigit(): Boolean = position < source.length && source[position] in '0'..'9'

        private fun skipWhitespace() {
            while (position < source.length && source[position].isWhitespace()) position++
        }

        private fun take(character: Char): Boolean {
            skipWhitespace()
            if (position < source.length && source[position] == character) {
                position++
                return true
            }
            return false
        }
    }

    private fun arg(args: List<Val>, i: Int): BigDecimal {
        require(i < args.size) { "缺少参数" }
        return (args[i] as? Val.Num)?.v ?: throw IllegalArgumentException("多值结果不能作为函数参数")
    }

    private fun intArg(args: List<Val>, i: Int): Long = arg(args, i).toBigIntegerExact().longValueExact()

    private fun applyFunction(rawName: String, args: List<Val>): Val {
        val name = rawName.lowercase()
        fun exact(n: Int) = require(args.size == n) { "$rawName 需要 $n 个参数" }
        fun atLeast(n: Int) = require(args.size >= n) { "$rawName 至少需要 $n 个参数" }
        return when (name) {
            "sqrt" -> { exact(1); val x = arg(args, 0); require(x.signum() >= 0) { "sqrt 需要非负实数" }; num(Math.sqrt(x.toDouble())) }
            "cbrt" -> { exact(1); num(Math.cbrt(arg(args, 0).toDouble())) }
            "abs" -> { exact(1); Val.Num(arg(args, 0).abs()) }
            "sign" -> { exact(1); Val.Num(BigDecimal.valueOf(arg(args, 0).signum().toLong())) }
            "exp" -> { exact(1); num(Math.exp(arg(args, 0).toDouble())) }
            "ln" -> { exact(1); val x = arg(args, 0); require(x.signum() > 0) { "ln 需要正数" }; num(Math.log(x.toDouble())) }
            "log10" -> { exact(1); val x = arg(args, 0); require(x.signum() > 0) { "log 需要正数" }; num(Math.log10(x.toDouble())) }
            "log2" -> { exact(1); val x = arg(args, 0); require(x.signum() > 0) { "log 需要正数" }; num(Math.log(x.toDouble()) / Math.log(2.0)) }
            "logb" -> { exact(2); val x = arg(args, 0); val b = arg(args, 1); require(x.signum() > 0 && b.signum() > 0 && b.signum() != 0) { "log 参数无效" }; num(Math.log(x.toDouble()) / Math.log(b.toDouble())) }
            "log" -> when (args.size) {
                1 -> { val x = arg(args, 0); require(x.signum() > 0) { "log 需要正数" }; num(Math.log10(x.toDouble())) }
                2 -> { val x = arg(args, 0); val b = arg(args, 1); require(x.signum() > 0 && b.signum() > 0 && b.signum() != 0) { "log 参数无效" }; num(Math.log(x.toDouble()) / Math.log(b.toDouble())) }
                else -> throw IllegalArgumentException("log 需要 1~2 个参数")
            }
            "pow" -> { exact(2); val x = arg(args, 0); val y = arg(args, 1); if (y.scale() <= 0 && y.abs() <= BigDecimal(MAX_POWER)) num(x.pow(y.intValueExact(), context)) else num(Math.pow(x.toDouble(), y.toDouble())) }
            "root" -> { exact(2); val x = arg(args, 0); val n = intArg(args, 1); require(n != 0L) { "root 的阶不能为 0" }; if (x.signum() < 0) { require(n % 2 != 0L) { "负数的偶次根无实数解" }; num(-Math.pow(-x.toDouble(), 1.0 / n)) } else num(Math.pow(x.toDouble(), 1.0 / n)) }
            "sin" -> { exact(1); num(Math.sin(arg(args, 0).toDouble())) }
            "cos" -> { exact(1); num(Math.cos(arg(args, 0).toDouble())) }
            "tan" -> { exact(1); num(Math.tan(arg(args, 0).toDouble())) }
            "asin" -> { exact(1); num(Math.asin(arg(args, 0).toDouble())) }
            "acos" -> { exact(1); num(Math.acos(arg(args, 0).toDouble())) }
            "atan" -> { exact(1); num(Math.atan(arg(args, 0).toDouble())) }
            "sinh" -> { exact(1); num(Math.sinh(arg(args, 0).toDouble())) }
            "cosh" -> { exact(1); num(Math.cosh(arg(args, 0).toDouble())) }
            "tanh" -> { exact(1); num(Math.tanh(arg(args, 0).toDouble())) }
            "degrees" -> { exact(1); num(Math.toDegrees(arg(args, 0).toDouble())) }
            "radians" -> { exact(1); num(Math.toRadians(arg(args, 0).toDouble())) }
            "hypot" -> { exact(2); num(Math.hypot(arg(args, 0).toDouble(), arg(args, 1).toDouble())) }
            "floor" -> { exact(1); Val.Num(arg(args, 0).setScale(0, RoundingMode.FLOOR)) }
            "ceil" -> { exact(1); Val.Num(arg(args, 0).setScale(0, RoundingMode.CEILING)) }
            "round" -> {
                require(args.size in 1..2) { "round 需要 1~2 个参数" }
                val x = arg(args, 0)
                val nd = if (args.size == 2) intArg(args, 1) else 0L
                require(nd in 0..1000) { "round 小数位过多" }
                Val.Num(x.setScale(nd.toInt(), RoundingMode.HALF_UP))
            }
            "min" -> { atLeast(1); Val.Num(args.map { arg(listOf(it), 0) }.minBy { it }) }
            "max" -> { atLeast(1); Val.Num(args.map { arg(listOf(it), 0) }.maxBy { it }) }
            "mod" -> { exact(2); val b = arg(args, 1); require(b.signum() != 0) { "mod 除数不能为 0" }; num(arg(args, 0).remainder(b).round(context)) }
            "gcd" -> { atLeast(2); Val.Num(bounded(BigDecimal(args.map { arg(listOf(it), 0).toBigIntegerExact().abs() }.reduce { a, b -> a.gcd(b) }))) }
            "lcm" -> { atLeast(2); Val.Num(bounded(BigDecimal(args.map { arg(listOf(it), 0).toBigIntegerExact().abs() }.reduce { a, b -> if (a.signum() == 0 || b.signum() == 0) BigInteger.ZERO else a.divide(a.gcd(b)).multiply(b) }))) }
            "factorial", "fact" -> { exact(1); Val.Num(factorialValue(arg(args, 0))) }
            "comb", "c", "ncr", "binomial" -> { exact(2); Val.Num(combValue(arg(args, 0), arg(args, 1))) }
            "perm", "p", "npr" -> { exact(2); Val.Num(permValue(arg(args, 0), arg(args, 1))) }
            "mean", "avg" -> { atLeast(1); val vals = args.map { arg(listOf(it), 0) }; num(vals.reduce { a, b -> a.add(b, context) }.divide(BigDecimal(vals.size), context)) }
            "sum_arithmetic_sequence" -> { exact(3); val first = arg(args, 0); val n = intArg(args, 1); val d = arg(args, 2); require(n >= 0) { "项数不能为负" }; num(BigDecimal(n).multiply(first.multiply(BigDecimal(2), context).add(d.multiply(BigDecimal(n - 1), context)), context).divide(BigDecimal(2), context)) }
            "sum_geometric_sequence" -> { exact(3); val first = arg(args, 0); val n = intArg(args, 1); val r = arg(args, 2); require(n >= 0) { "项数不能为负" }; if (r.compareTo(BigDecimal.ONE) == 0) num(first.multiply(BigDecimal(n), context)) else num(first.multiply(r.pow(n.toInt(), context).subtract(BigDecimal.ONE), context).divide(r.subtract(BigDecimal.ONE), context)) }
            "divisors" -> { exact(1); Val.Text(divisorsText(arg(args, 0))) }
            "factors", "prime_factors", "primefactors" -> { exact(1); Val.Text(factorsText(arg(args, 0))) }
            "isprime", "is_prime", "prime" -> { exact(1); Val.Text(isPrimeText(arg(args, 0))) }
            "solve_quadratic" -> { exact(3); Val.Text(quadraticText(arg(args, 0).toDouble(), arg(args, 1).toDouble(), arg(args, 2).toDouble())) }
            else -> throw IllegalArgumentException("Unknown function '$rawName'")
        }
    }
}
