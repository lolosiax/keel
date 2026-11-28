// 由 keel-plugin-ksp 生成，不要手改。
package moe.lolosia.keel.plugins.ai.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/** 上游回传的 token 用量；没有 `usage` 时整体为 `null`。 */
@PublicApi
@Serializable
data class AiUsage(
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val totalTokens: Long = 0,
    /** 命中前缀缓存的输入 token；DeepSeek 独有，缺省 0。 */
    val cacheHitTokens: Long = 0,
)
