// 由 keel-plugin-ksp 生成，不要手改。
package moe.lolosia.keel.plugins.ai.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/** 一条会话消息；`role` 取 `system` / `user` / `assistant`。 */
@PublicApi
@Serializable
data class AiMessage(
    val role: String,
    val content: String,
)
