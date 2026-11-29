package moe.lolosia.keel.plugins.ai.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/**
 * 一次对话请求。
 *
 * @property messages 本轮消息；[conversationId] 非空时由服务端记忆补全历史
 * @property system 追加的系统提示词，排在最前面
 * @property model 覆盖配置里的模型名
 * @property temperature 覆盖配置里的采样温度
 * @property maxTokens 覆盖配置里的生成上限
 * @property topP 覆盖配置里的核采样
 * @property stop 覆盖配置里的停止词
 * @property conversationId 会话 id；非空时启用插件内滑动窗口记忆
 * @property tools 允许本次对话调用的工具名（来自 `@Tool` 生成表）
 */
@PublicApi
@Serializable
data class AiChatRequest(
    val messages: List<AiMessage> = emptyList(),
    val system: String? = null,
    val model: String? = null,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val topP: Double? = null,
    val stop: List<String> = emptyList(),
    val conversationId: String? = null,
    val tools: List<String> = emptyList(),
)
