package com.example.myai.memory

import com.example.myai.data.MsgRole
import com.example.myai.data.SessionMessage
import com.example.myai.util.Tokens

/**
 * 会话压缩模块（**手动触发**，非自动）。
 *
 * 职责：把当前会话里“比较早的历史对话”交给大模型总结成一段【会话摘要】，
 * 保留最近 [keepRecentTurns] 轮原文不动，用摘要替换掉更早那一大段原始对话，
 * 从而降低上下文 token 占用；结果只更新内存中的会话消息列表，
 * **不会自动写入向量记忆库**（与 [MemoryManager] 长期记忆模块完全独立）。
 *
 * 设计要点：
 * - 纯逻辑 + 依赖注入：真正调用大模型的动作由外部传入的 [summarize] 挂起函数完成，
 *   本模块不依赖网络层，便于测试与复用；大模型失败/返回空 → 触发失败回调、保持原样、不抛异常。
 * - 全程可被上层协程调用；[Callbacks] 回调假定在调用所在线程（主线程）触发，便于直接刷 UI。
 * - “占用率阈值 → 是否允许压缩”的判定依赖 [Tokens] 估算器，满足“按钮灰不灰”的 UI 需求。
 */
class ConversationCompressor(
    /** 上下文占用率超过该阈值才允许压缩（豆包需求：>60%）。 */
    val threshold: Float = 0.60f,
) {

    /** 压缩过程 UI 回调：开始、进行中、成功、失败。上层据此展示加载态并刷新圆环。 */
    interface Callbacks {
        fun onCompressStart()
        fun onCompressing()
        /** @param savedTokens 估算节省的 token；@param summarizedCount 被合并进摘要的旧消息条数 */
        fun onCompressSuccess(savedTokens: Int, summarizedCount: Int)
        fun onCompressFail(reason: String)
    }

    /** 压缩结果：新的会话消息列表（摘要 + 最近若干轮原文）。 */
    data class Result(
        val messages: List<SessionMessage>,
        val summarizedCount: Int,
        val savedTokens: Int,
    )

    /**
     * 内置压缩提示词：要求简洁、保留关键信息（用户需求 / 之前约定 / 代码细节 / 重要结论），去废话。
     * 作为 system 提示传给大模型，待压缩的较早对话作为历史消息窗口传入。
     */
    val compressPrompt: String =
        "你是一个“对话历史压缩器”。请把随后提供的较早多轮对话，压缩成一段简洁的中文会话摘要。要求：\n" +
                "1) 只输出摘要正文本身，不要任何前缀、标题、解释或“以下是摘要”之类的话；\n" +
                "2) 必须保留：用户的核心需求与目标、此前双方已达成的约定、关键代码/文件名/接口/参数等细节、重要结论与决策、尚未完成的事项；\n" +
                "3) 删除寒暄、重复、无关与废话；\n" +
                "4) 用紧凑的短句或要点式表达，尽量短但信息密度要高；\n" +
                "5) 若涉及代码，保留关键片段或精确描述，不要臆造不存在的内容。"

    /** 在内置压缩提示词后追加“目标长度约为原文 [ratioPct]%”的约束，供用户指定压缩比例。 */
    fun compressPromptFor(ratioPct: Int): String =
        compressPrompt + "\n6) 摘要总长度控制在原文的约 $ratioPct%（信息密度优先，宁短勿长，不要逐句复述）。"

    // ---- token 估算与“是否可压缩”判定（依赖 Tokens 计算器）----

    /** 估算当前会话上下文的总 token（含系统提示词 + 全部消息）。 */
    fun estimateContextTokens(systemPrompt: String, messages: List<SessionMessage>): Int {
        var t = Tokens.estimate(systemPrompt)
        for (m in messages) t += Tokens.estimate(m.text)
        return t
    }

    /**
     * 占用率 = 已用 tokens / 模型上下文窗口；窗口<=0 返回 0。
     * 注：[usedTokens] 由上层传入“最近一次真实输入 tokens”（接口返回，比字符估算准），
     * 因此压缩后圆环不会实时变化，只有下一次发消息拿到新的真实用量时才更新。
     */
    fun usageRatio(usedTokens: Long, contextWindow: Int): Float =
        if (contextWindow > 0) usedTokens.toFloat() / contextWindow else 0f

    /**
     * 是否允许压缩：占用率 > [threshold] 返回 true（按钮点亮），否则 false（按钮置灰）。
     * 注意：这里只看占用率；“是否有更早内容可压缩”由 [compress] 进一步判定。
     */
    fun canCompress(usedTokens: Long, contextWindow: Int): Boolean =
        contextWindow > 0 && usageRatio(usedTokens, contextWindow) > threshold

    /**
     * 计算“压缩边界”下标：最近 [keepRecentTurns] 轮（一轮 = 一条 user 及其后续）之前的消息 [0, splitIndex) 将被压缩。
     * 返回 <=0 表示没有更早的内容可压缩（消息太少或全都在保留窗口内）。
     */
    fun computeSplitIndex(messages: List<SessionMessage>, keepRecentTurns: Int): Int {
        if (keepRecentTurns <= 0) return messages.size   // 全压缩：边界置于末尾
        var userSeen = 0
        for (i in messages.indices.reversed()) {
            if (messages[i].role == MsgRole.User) {
                userSeen++
                if (userSeen == keepRecentTurns) return i // 保留从这条 user 开始的最近 N 轮
            }
        }
        return 0 // user 轮数不足 keepRecentTurns，全部算最近，无可压缩
    }

    /**
     * 执行压缩：保留最近 [keepRecentTurns] 轮原文，把更早的历史交给 [summarize] 生成摘要，
     * 用一条【会话摘要】消息替换那段旧对话。
     *
     * @param summarize 由外部注入：接收“较早的消息列表”，返回摘要文本；失败或空返回 null（触发失败回调、保持原样）。
     * @return 成功返回 [Result]；没有可压缩内容或摘要失败返回 null（并已触发 [Callbacks.onCompressFail]）。
     */
    suspend fun compress(
        messages: List<SessionMessage>,
        keepRecentTurns: Int,
        summarize: suspend (List<SessionMessage>) -> String?,
        callbacks: Callbacks,
    ): Result? {
        val splitIndex = computeSplitIndex(messages, keepRecentTurns)
        if (splitIndex <= 0) {
            callbacks.onCompressFail("没有比“保留轮次”更早的对话可压缩")
            return null
        }
        callbacks.onCompressStart()

        val older = messages.subList(0, splitIndex).toList()
        val recent = messages.subList(splitIndex, messages.size).toList()

        callbacks.onCompressing()
        val summary = summarize(older)?.trim()?.takeIf { it.isNotEmpty() }
        if (summary == null) {
            // 大模型失败/空：保持原样，不改动消息列表
            callbacks.onCompressFail("大模型未返回摘要，会话已保持原样")
            return null
        }

        val summaryMsg = SessionMessage(MsgRole.Assistant, "【会话摘要：$summary】")
        val newMessages = listOf(summaryMsg) + recent

        val beforeTok = older.sumOf { Tokens.estimate(it.text) }
        val afterTok = Tokens.estimate(summaryMsg.text)
        val saved = (beforeTok - afterTok).coerceAtLeast(0)

        callbacks.onCompressSuccess(saved, older.size)
        return Result(newMessages, summarizedCount = older.size, savedTokens = saved)
    }
}
