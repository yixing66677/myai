package com.example.myai.net

import com.example.myai.data.ModelConfig
import com.example.myai.data.Store

/**
 * 本地模型的查询入口。
 *
 * 推理早就搬到内置 llama-server（见 [LocalServer]），这里只剩「按 modelId 找配置」一件事。
 *
 * 曾经在这里手写的那一整套已经全部删掉：
 *  - 手拼 ChatML（buildPrompt）
 *  - 调模板渲染 prompt（renderPrompt / LlamaBridge.renderChat）
 *  - 开思考时预填 `<\think>` 标签
 *  - 从流里逐个字符猜 `<\think>` / `<\think>` 的 ThinkSplitter
 *
 * 现在思考内容由 server 按模板直接写进 reasoning_content，App 侧和云端共用同一套解析，
 * 不再有任何"猜标签"的逻辑。
 */
object LocalChat {

    fun findLocalModel(modelId: String): ModelConfig? =
        Store.models.firstOrNull { it.isLocalChat && it.modelId == modelId }
}