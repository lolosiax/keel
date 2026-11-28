package moe.lolosia.keel.plugins.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.onWorker
import moe.lolosia.keel.api.web.ApiException
import moe.lolosia.keel.plugins.ai.api.dto.AiChatReply
import moe.lolosia.keel.plugins.ai.api.dto.AiChatRequest
import moe.lolosia.keel.plugins.ai.api.dto.AiStreamAccepted
import moe.lolosia.keel.plugins.ai.api.dto.AiStreamRequest
import moe.lolosia.keel.plugins.ai.api.dto.AiUsage
import moe.lolosia.keel.plugins.ai.db.TokenUsageRepository
import moe.lolosia.keel.plugins.ai.llm.ChatClient
import moe.lolosia.keel.plugins.ai.llm.ChatMessage
import moe.lolosia.keel.plugins.ai.llm.ChatRequestSpec
import moe.lolosia.keel.plugins.ai.llm.ChatTool
import moe.lolosia.keel.plugins.ai.llm.ChatUsage
import moe.lolosia.keel.plugins.ai.llm.LlmSettings
import moe.lolosia.keel.plugins.ai.llm.ToolInspector
import kotlin.uuid.Uuid

/**
 * 对话业务的公共部分：把 DTO 转成协议消息、按配置构造请求、记账。
 */
internal object AiChatService {

    /** 流式事件名；前端按 `requestId` 过滤。 */
    const val EVENT_DELTA: String = "ai.delta"
    const val EVENT_DONE: String = "ai.done"
    const val EVENT_ERROR: String = "ai.error"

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
        val history = req.messages.mapNotNull { message ->
            when (message.role.lowercase()) {
                "system" -> ChatMessage.System(message.content)
                "assistant" -> ChatMessage.Assistant(message.content)
                "user" -> ChatMessage.User(message.content)
                else -> null
            }
        }.toMutableList()
        req.system?.takeIf { it.isNotBlank() }?.let { history.add(0, ChatMessage.System(it)) }
        if (history.isEmpty()) throw ApiException(400, "对话请求没有消息")

        val runtime = settings.withOverrides(req)
        val spec = ChatClient(runtime).prompt().messages(history)
        if (tools.isNotEmpty()) spec.tools(*tools.toTypedArray())
        inspect?.let { spec.inspect(it) }
        return spec
    }

    /** 一次性对话：跑完整条流后返回文本与用量。 */
    suspend fun chat(context: PluginContext, req: AiChatRequest): AiChatReply {
        val spec = prepare(context, req)
        var usage: ChatUsage? = null
        val text = spec.onUsage { usage = it }.text()
        recordUsage(usage)
        return AiChatReply(content = text, usage = usage?.toDto())
    }

    /**
     * 启动流式对话：立即返回 [AiStreamAccepted]，增量经 SSE 推给发起用户。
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

    private suspend fun runStream(
        context: PluginContext,
        userId: String?,
        requestId: String,
        spec: ChatRequestSpec,
    ) {
        var usage: ChatUsage? = null
        val content = StringBuilder()
        try {
            spec.onUsage { usage = it }.stream().collect { delta ->
                content.append(delta)
                publish(
                    context,
                    userId,
                    EVENT_DELTA,
                    buildJsonObject {
                        put("requestId", requestId)
                        put("delta", delta)
                    }.toString(),
                )
            }
            recordUsage(usage)
            publish(
                context,
                userId,
                EVENT_DONE,
                buildJsonObject {
                    put("requestId", requestId)
                    put("content", content.toString())
                    usage?.let { put("usage", it.toJson()) }
                }.toString(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.warn("流式对话失败（$requestId）：${e.message}", tag = "AI")
            publish(
                context,
                userId,
                EVENT_ERROR,
                buildJsonObject {
                    put("requestId", requestId)
                    put("message", e.message ?: "对话失败")
                }.toString(),
            )
        }
    }

    private fun publish(context: PluginContext, userId: String?, event: String, data: String) {
        runCatching { context.host.broadcastSse(event, data, userId = userId) }
            .onFailure { Log.warn("SSE 推送失败：${it.message}", tag = "AI") }
    }

    /** 记一次调用：按当前北京时间小时桶累加落库。 */
    private fun recordUsage(usage: ChatUsage?) {
        runCatching { TokenUsageRepository.record(usage) }
            .onFailure { Log.warn("token 用量落库失败：${it.message}", tag = "AI") }
    }

    private fun LlmSettings.withOverrides(req: AiChatRequest): LlmSettings = copy(
        model = req.model?.takeIf { it.isNotBlank() } ?: model,
        temperature = req.temperature ?: temperature,
    )

    private fun ChatUsage.toDto(): AiUsage = AiUsage(
        promptTokens = promptTokens.toLong(),
        completionTokens = completionTokens.toLong(),
        totalTokens = totalTokens.toLong(),
        cacheHitTokens = cacheHitTokens.toLong(),
    )

    private fun ChatUsage.toJson() = buildJsonObject {
        put("promptTokens", promptTokens)
        put("completionTokens", completionTokens)
        put("totalTokens", totalTokens)
        put("cacheHitTokens", cacheHitTokens)
    }
}
