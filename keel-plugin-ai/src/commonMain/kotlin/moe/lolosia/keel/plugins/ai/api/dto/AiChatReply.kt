package moe.lolosia.keel.plugins.ai.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/**
 * 一次对话的结果。
 *
 * @property content 最终文本
 * @property usage token 用量；上游未返回时为 `null`
 * @property finishReason 上游结束原因（`stop` / `length` / `tool_calls` 等）
 */
@PublicApi
@Serializable
data class AiChatReply(
    val content: String,
    val usage: AiUsage? = null,
    val finishReason: String? = null,
)
