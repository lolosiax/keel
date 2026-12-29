package moe.lolosia.keel.plugins.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.onWorker
import moe.lolosia.keel.api.web.ApiException
import moe.lolosia.keel.plugins.ai.api.dto.*
import moe.lolosia.keel.plugins.ai.db.TokenUsageRepository
import moe.lolosia.keel.plugins.ai.llm.*
import kotlin.uuid.Uuid

/**
 * 对话业务的公共部分：把 DTO 转成协议消息、按配置构造请求、记账。
 */
internal object AiChatService {

    /** 流式事件名；前端按 `requestId` 过滤。 */
    const val EVENT_DELTA: String = "ai.delta"
    const val EVENT_DONE: String = "ai.done"
    const val EVENT_ERROR: String = "ai.error"

    /** 插件内会话记忆：进程内 + 滑动窗口，避免长会话无限增长。 */
    private val memory: ChatMemory = WindowChatMemory(InMemoryChatMemory(), maxMessages = 40)

    /** 按配置构造一次请求；[tools] / [inspect] 留给插件内部的工具场景。 */
    suspend fun prepare(
        context: PluginContext,
        req: AiChatRequest,
        tools: List<ChatTool> = emptyList(),
        inspect: (ToolInspector.() -> Unit)? = null,
    ): ChatRequestSpec {
        // 读配置是同步反向请求：显式回到 Worker 线程，避免在 compute 线程上阻塞等待
        val settings = context.onWorker { AiSettings(this).resolve() }
        if (settings.apiKey.isBlank()) {
            throw ApiException(
                503,
                "未配置大模型密钥：请在 config/plugins/ai.yaml 填写 llm.apiKey，或设置环境变量 ${settings.apiKeyEnv}",
            )
        }
        val history = req.messages.mapNotNull { message -> message.toChatMessage() }.toMutableList()
        req.system?.takeIf { it.isNotBlank() }?.let { history.add(0, ChatMessage.System(it)) }

        val requested = if (req.tools.isEmpty()) emptyList() else AiTools.select(req.tools)
        val allTools = (tools + requested).distinctBy { it.name }

        val spec = ChatClient(settings).prompt()
            .options(req.toOptions())
            .messages(history)
        if (allTools.isNotEmpty()) spec.tools(*allTools.toTypedArray())
        inspect?.let { spec.inspect(it) }
        req.conversationId?.takeIf { it.isNotBlank() }?.let { spec.memory(memory, it) }
        return spec
    }

    /** 一次性对话：跑完整条流后返回文本、用量与结束原因。 */
    suspend fun chat(context: PluginContext, req: AiChatRequest): AiChatReply {
        val spec = prepare(context, req)
        var total: ChatUsage? = null
        spec.onUsage { total = total?.plus(it) ?: it }
        val response = spec.call()
        recordUsage(total)
        return AiChatReply(
            content = response.content,
            usage = total?.toDto(),
            finishReason = response.finishReason,
        )
    }

    /**
     * 启动流式对话：立即返回 [AiStreamAccepted]，增量经 Host SSE 推给发起用户。
     *
     * 只推给调用者本人（`userId`），不会广播给其它登录用户。
     */
    suspend fun stream(context: PluginContext, userId: String?, req: AiStreamRequest): AiStreamAccepted {
        val requestId = req.requestId?.takeIf { it.isNotBlank() } ?: Uuid.random().toString()
        // 先同步校验一遍配置与消息，让「没配 key / 空消息」这类错误直接以 4xx/5xx 返回
        val spec = prepare(context, req.request)
        context.scope.launch {
            runStream(context, userId, requestId, spec)
        }
        return AiStreamAccepted(requestId)
    }

    /**
     * 流式事件：HTTP SSE 与跨插件 [moe.lolosia.keel.plugins.ai.api.service.AiChat.stream] 共用。
     */
    suspend fun events(
        context: PluginContext,
        req: AiChatRequest,
        requestId: String? = null,
    ): Flow<AiChatEvent> {
        val id = requestId?.takeIf { it.isNotBlank() } ?: Uuid.random().toString()
        return events(prepare(context, req), id)
    }

    /**
     * 真正的 HTTP SSE：由 Host 把返回的 `Flow` 逐块写回同一个响应。
     *
     * 与 [stream] 的区别是增量不经过广播队列，天然带背压，也不会因为队列满而丢帧。
     */
    suspend fun sseFrames(
        context: PluginContext,
        req: AiChatRequest,
        requestId: String? = null,
    ): Flow<ByteArray> {
        val id = requestId?.takeIf { it.isNotBlank() } ?: Uuid.random().toString()
        return events(prepare(context, req), id).map { it.toFrame() }
    }

    private fun events(spec: ChatRequestSpec, requestId: String): Flow<AiChatEvent> = flow {
        var total: ChatUsage? = null
        spec.onUsage { total = total?.plus(it) ?: it }
        val content = StringBuilder()
        try {
            spec.stream().collect { delta ->
                content.append(delta)
                emit(AiChatEvent.delta(requestId, delta))
            }
            recordUsage(total)
            emit(AiChatEvent.done(requestId, content.toString(), total?.toDto()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.warn("流式对话失败（$requestId）：${e.message}", tag = "AI")
            emit(AiChatEvent.error(requestId, e.message ?: "对话失败"))
        }
    }

    /** 广播路径复用同一份事件流，保持两条 SSE 通道语义一致。 */
    private suspend fun runStream(
        context: PluginContext,
        userId: String?,
        requestId: String,
        spec: ChatRequestSpec,
    ) {
        events(spec, requestId).collect { event ->
            publish(context, userId, event.eventName(), event.dataJson().toString())
        }
    }

    private fun publish(context: PluginContext, userId: String?, event: String, data: String) {
        runCatching { context.host.broadcastSse(event, data, userId = userId) }
            .onFailure { Log.warn("SSE 推送失败：${it.message}", tag = "AI") }
    }

    private fun AiChatEvent.toFrame(): ByteArray = sseFrame(eventName(), dataJson())

    private fun AiChatEvent.eventName(): String = when (type) {
        AiChatEvent.TYPE_DELTA -> EVENT_DELTA
        AiChatEvent.TYPE_DONE -> EVENT_DONE
        else -> EVENT_ERROR
    }

    private fun AiChatEvent.dataJson(): JsonObject = buildJsonObject {
        put("requestId", requestId)
        when (type) {
            AiChatEvent.TYPE_DELTA -> put("delta", delta.orEmpty())
            AiChatEvent.TYPE_DONE -> {
                put("content", content.orEmpty())
                usage?.let { put("usage", it.toJson()) }
            }

            else -> put("message", message ?: "对话失败")
        }
    }

    private fun sseFrame(event: String, data: JsonObject): ByteArray =
        "event: $event\ndata: $data\n\n".encodeToByteArray()

    /** 记一次调用：按当前北京时间小时桶累加落库。 */
    private fun recordUsage(usage: ChatUsage?) {
        runCatching { TokenUsageRepository.record(usage) }
            .onFailure { Log.warn("token 用量落库失败：${it.message}", tag = "AI") }
    }

    private fun AiMessage.toChatMessage(): ChatMessage? = when (role.lowercase()) {
        "system" -> ChatMessage.System(content)
        "assistant" -> ChatMessage.Assistant(content.takeIf { it.isNotBlank() })
        "user" -> buildList {
            if (content.isNotBlank()) add(ContentPart.Text(content))
            images.forEach { add(ContentPart.Image(it)) }
        }.takeIf { it.isNotEmpty() }?.let { ChatMessage.User(it) }

        "tool" -> toolCallId?.let { ChatMessage.ToolResult(it, name.orEmpty(), content) }
        else -> null
    }

    private fun AiChatRequest.toOptions(): ChatOptions = ChatOptions(
        model = model?.takeIf { it.isNotBlank() },
        temperature = temperature,
        maxTokens = maxTokens,
        topP = topP,
        stop = stop,
    )

    private fun ChatUsage.toDto(): AiUsage = AiUsage(
        promptTokens = promptTokens.toLong(),
        completionTokens = completionTokens.toLong(),
        totalTokens = totalTokens.toLong(),
        cacheHitTokens = cacheHitTokens.toLong(),
    )

    private fun AiUsage.toJson() = buildJsonObject {
        put("promptTokens", promptTokens)
        put("completionTokens", completionTokens)
        put("totalTokens", totalTokens)
        put("cacheHitTokens", cacheHitTokens)
    }
}
