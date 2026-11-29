package moe.lolosia.keel.plugins.ai.api.service

import kotlinx.coroutines.flow.Flow
import moe.lolosia.keel.api.annotation.PublicApi
import moe.lolosia.keel.plugins.ai.api.dto.AiChatEvent
import moe.lolosia.keel.plugins.ai.api.dto.AiChatReply
import moe.lolosia.keel.plugins.ai.api.dto.AiChatRequest

/**
 * 通用文本对话（OpenAI 兼容协议）。
 *
 * 一次性调用用 [chat]；需要逐段增量时用 [stream]。
 */
@PublicApi
interface AiChat {

    /** 跑完一次对话（含工具轮次）后返回完整文本、用量与结束原因。 */
    suspend fun chat(req: AiChatRequest): AiChatReply

    /** 流式对话：按顺序产出增量与结束 / 错误事件。 */
    fun stream(req: AiChatRequest): Flow<AiChatEvent>
}
