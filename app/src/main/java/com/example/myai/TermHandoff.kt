package com.example.myai

/**
 * 终端 → 聊天输入框的一次性交接。
 * 走进程内静态而不是 Intent 结果：聊天页可能早就停在后台，回到前台时再取，
 * 而且文件正文可能几十 KB，塞 Intent 有 TransactionTooLargeException 风险。
 */
object TermHandoff {
    data class File(val name: String, val path: String, val content: String)

    @Volatile
    var pending: File? = null
}
