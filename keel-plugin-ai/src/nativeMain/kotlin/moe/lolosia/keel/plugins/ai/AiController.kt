package moe.lolosia.keel.plugins.ai

import moe.lolosia.keel.api.web.*
import moe.lolosia.keel.plugins.ai.api.dto.AiChatReply
import moe.lolosia.keel.plugins.ai.api.dto.AiChatRequest
import moe.lolosia.keel.plugins.ai.api.dto.AiStreamAccepted
import moe.lolosia.keel.plugins.ai.api.dto.AiStreamRequest
import moe.lolosia.keel.plugins.ai.api.dto.TokenUsageSnapshot
import moe.lolosia.keel.plugins.ai.db.TokenUsageRepository

/**
 * AI 的 HTTP 面。
 *
 * - `/chat`：一次性对话，直接回完整文本与用量；
 * - `/chat/stream`：受理后立即返回 `requestId`，增量经 Host SSE 推给发起用户；
 * - `/chat/sse`：真正的流式响应，增量直接写在本次请求的 SSE 响应体里；
 * - `/usage`：今日累计用量（明细桶走 `TokenUsageReader` 契约，供仪表盘读）。
 */
@Controller("/api/ai")
object AiController {

    @POST("/chat")
    suspend fun chat(ctx: Context, @Body req: AiChatRequest): AiChatReply =
        AiChatService.chat(ctx.plugin, req)

    @POST("/chat/stream")
    suspend fun stream(ctx: Context, @Body req: AiStreamRequest): AiStreamAccepted =
        AiChatService.stream(ctx.plugin, ctx.userId(), req)

    @POST("/chat/sse")
    suspend fun chatSse(ctx: Context, @Body req: AiChatRequest): HttpResponse =
        HttpResponse(
            headers = mapOf(
                "Cache-Control" to "no-cache",
                "X-Accel-Buffering" to "no",
            ),
            body = ResponseBody.Stream(
                flow = AiChatService.sseFrames(ctx.plugin, req),
                contentType = "text/event-stream; charset=utf-8",
            ),
        )

    @POST("/usage")
    @Permission("ai.usage")
    suspend fun usage(): TokenUsageSnapshot = TokenUsageRepository.today()
}
