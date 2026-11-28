// 由 keel-plugin-ksp 生成，不要手改。
package moe.lolosia.keel.plugins.ai.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/** 一个北京时间小时桶的用量（`hourBucket` 形如 `2026-11-28T14`）。 */
@PublicApi
@Serializable
data class TokenUsageBucket(
    val hourBucket: String,
    val requests: Long = 0,
    val promptTokens: Long = 0,
    val cacheHitTokens: Long = 0,
    val completionTokens: Long = 0,
    val updatedAt: String = "",
)
