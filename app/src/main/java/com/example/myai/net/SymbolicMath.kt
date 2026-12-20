package com.example.myai.net

import org.matheclipse.core.basic.AndroidLoggerFix
import org.matheclipse.core.eval.ExprEvaluator
import org.matheclipse.core.interfaces.IExpr
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 符号 / 高级数学引擎（Symja / matheclipse-core）。当 [Calculator] 的纯数值精确快路无法处理的表达式
 * ——积分、求导、解方程、化简、矩阵、含变量的式子、一般幂、精确分数——回落到这里，求「全能」。
 *
 * ExprEvaluator 非线程安全且不提供内置取消，故用单线程 executor 串行执行并加超时兜底；
 * 输入设长度上限。Symja 是纯 Java 计算机代数系统，不解释/执行任何主机代码（不会跑 Java 命令），
 * 因此对模型输入无需像系统命令那样做白名单式防护。
 */
object SymbolicMath {
    private const val MAX_LENGTH = 8192
    private const val TIMEOUT_MS = 10_000L

    // ExprEvaluator 的静态初始化会调 log4j 无参 getLogger()，在 Android 上无法解析调用者类而抛异常；
    // Symja 自带的 AndroidLoggerFix.fix() 给 log4j 装上基于栈回溯的调用者解析器，必须先于首次构造执行。
    private val evaluator: ExprEvaluator by lazy {
        AndroidLoggerFix.fix()
        ExprEvaluator()
    }
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Symja-Eval").apply { isDaemon = true }
    }

    /** 求值并返回可读文本；失败/超时统一抛 [IllegalArgumentException]，由调用方转成给模型的 error。 */
    fun evaluate(expression: String): String {
        require(expression.isNotBlank()) { "表达式为空" }
        require(expression.length <= MAX_LENGTH) { "表达式过长" }
        val future: Future<String> = executor.submit(Callable { render(evaluator.evaluate(expression)) })
        return try {
            future.get(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (te: TimeoutException) {
            future.cancel(true)
            throw IllegalArgumentException("计算超时：表达式可能过于复杂")
        } catch (ee: ExecutionException) {
            throw IllegalArgumentException(ee.cause?.message ?: "无法计算该表达式")
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalArgumentException("计算被中断")
        }
    }

    private fun render(expr: IExpr): String {
        val text = expr.toString().trim()
        require(text.isNotEmpty() && !text.equals("Null", true) && !text.equals("Indeterminate", true)) {
            "结果为空或未定义"
        }
        return text
    }
}
