package moe.lolosia.keel.plugins.ai

import kotlinx.coroutines.flow.*
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.annotation.Singleton
import moe.lolosia.keel.plugins.ai.api.dto.AiChatEvent
import moe.lolosia.keel.plugins.ai.api.dto.AiChatReply
import moe.lolosia.keel.plugins.ai.api.dto.AiChatRequest
import moe.lolosia.keel.plugins.ai.api.dto.TokenUsageBucket
import moe.lolosia.keel.plugins.ai.api.dto.TokenUsageSnapshot
import moe.lolosia.keel.plugins.ai.api.service.AiChat
import moe.lolosia.keel.plugins.ai.api.service.TokenUsageReader
import moe.lolosia.keel.plugins.ai.db.TokenUsageRepository

/** [AiChat] 的实现：一次调用走请求 / 应答，流式调用走跨插件 Flow。 */
@Singleton
class AiChatImpl(private val context: PluginContext) : AiChat {

    override suspend fun chat(req: AiChatRequest): AiChatReply = AiChatService.chat(context, req)

    override fun stream(req: AiChatRequest): Flow<AiChatEvent> = flow {
        AiChatService.events(context, req).collect { emit(it) }
    }
}

/** [TokenUsageReader] 的实现：今日与历史桶都直接读库（重启后仍然连续）。 */
@Singleton
class TokenUsageReaderImpl : TokenUsageReader {

    override suspend fun today(): TokenUsageSnapshot =
        runCatching { TokenUsageRepository.today() }
            .onFailure { Log.warn("读取今日 token 用量失败：${it.message}", tag = "AI") }
            .getOrElse { TokenUsageSnapshot(day = dayKey()) }

    override suspend fun recent(limit: Int): List<TokenUsageBucket> =
        runCatching { TokenUsageRepository.recent(limit) }
            .onFailure { Log.warn("读取 token 用量失败：${it.message}", tag = "AI") }
            .getOrDefault(emptyList())
}
