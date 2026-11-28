package moe.lolosia.keel.plugins.ai.api.dto

import kotlinx.serialization.Serializable

/** 流式对话请求；[requestId] 留空时由插件生成，前端用它过滤 SSE 事件。 */
@Serializable
data class AiStreamRequest(
    val requestId: String? = null,
    val request: AiChatRequest = AiChatRequest(),
)

/** 流式对话已受理：后续增量走 SSE。 */
@Serializable
data class AiStreamAccepted(val requestId: String)
