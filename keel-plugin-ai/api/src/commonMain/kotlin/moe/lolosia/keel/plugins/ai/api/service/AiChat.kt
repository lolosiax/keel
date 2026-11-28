// 由 keel-plugin-ksp 生成，不要手改。
package moe.lolosia.keel.plugins.ai.api.service

import moe.lolosia.keel.api.annotation.PublicApi
import moe.lolosia.keel.plugins.ai.api.dto.AiChatReply
import moe.lolosia.keel.plugins.ai.api.dto.AiChatRequest

/**
 * 通用文本对话（OpenAI 兼容协议）。
 *
 * 跨插件调用是请求 / 应答语义；需要逐段增量时走插件的 HTTP 流式入口（SSE 推送）。
 */
@PublicApi
interface AiChat {

    /** 跑完一次对话（含工具轮次）后返回完整文本与用量。 */
    suspend fun chat(req: AiChatRequest): AiChatReply
}
