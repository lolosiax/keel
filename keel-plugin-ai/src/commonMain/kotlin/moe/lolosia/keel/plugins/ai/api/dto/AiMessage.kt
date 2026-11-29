package moe.lolosia.keel.plugins.ai.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/**
 * 一条会话消息；`role` 取 `system` / `user` / `assistant` / `tool`。
 *
 * @property content 文本内容；`tool` 角色放工具返回值
 * @property images 用户消息附带的图片（外链或 `data:` URL）
 * @property toolCallId `tool` 角色对应 assistant 消息里工具调用的 id
 * @property name `tool` 角色的工具名
 */
@PublicApi
@Serializable
data class AiMessage(
    val role: String,
    val content: String,
    val images: List<String> = emptyList(),
    val toolCallId: String? = null,
    val name: String? = null,
)
