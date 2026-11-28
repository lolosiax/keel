package moe.lolosia.keel.plugins.ai.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/** 今日（北京时间）累计用量。 */
@PublicApi
@Serializable
data class TokenUsageSnapshot(
    val day: String,
    val requests: Long = 0,
    val promptTokens: Long = 0,
    val cacheHitTokens: Long = 0,
    val completionTokens: Long = 0,
)
