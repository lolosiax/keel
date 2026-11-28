package moe.lolosia.keel.plugins.ai.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/** 一次对话的结果。 */
@PublicApi
@Serializable
data class AiChatReply(
    val content: String,
    val usage: AiUsage? = null,
)
