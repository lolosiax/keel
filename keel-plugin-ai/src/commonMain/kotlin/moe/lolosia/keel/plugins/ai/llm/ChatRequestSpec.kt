package moe.lolosia.keel.plugins.ai.llm

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import moe.lolosia.keel.api.Log
import kotlin.time.Duration.Companion.seconds

/**
 * 一次对话请求的链式构建器（对标 Spring AI 的 `ChatClientRequestSpec`）。
 *
 * 通过 [ChatClient.prompt] 获取；配置系统 / 用户提示词、工具与拦截器后，
 * 由 [stream] 触发（冷流，收集才开始发请求）。
 */
class ChatRequestSpec internal constructor(
    private val settings: LlmSettings,
) {

    private var systemPrompt: String? = null
    private val userParts = mutableListOf<ContentPart>()
    private val extraMessages = mutableListOf<ChatMessage>()
    private val tools = mutableListOf<ChatTool>()
    private var toolChoice: ToolChoice = ToolChoice.Auto
    private var inspector: ToolInspector? = null
    private var usageHandler: (suspend (ChatUsage) -> Unit)? = null

    /** 设置系统提示词。 */
    fun system(text: String): ChatRequestSpec = apply { systemPrompt = text }

    /** 追加一段用户文本。 */
    fun user(text: String): ChatRequestSpec = apply { userParts += ContentPart.Text(text) }

    /** 追加一张用户图片（字节 + MIME）；[detail] 为 `low` / `original` 等。 */
    fun image(bytes: ByteArray, mime: String, detail: String? = null): ChatRequestSpec =
        apply { userParts += ContentPart.Image(dataUrl(bytes, mime), detail) }

    /** 追加一张用户图片（外链或 `data:` URL）；[detail] 为 `low` / `original` 等。 */
    fun imageUrl(url: String, detail: String? = null): ChatRequestSpec =
        apply { userParts += ContentPart.Image(url, detail) }

    /** 追加显式历史消息。 */
    fun messages(list: List<ChatMessage>): ChatRequestSpec = apply { extraMessages += list }

    /** 注册可被模型调用的工具。 */
    fun tools(vararg tools: ChatTool): ChatRequestSpec = apply { this.tools += tools }

    /** 设置工具选择策略。 */
    fun toolChoice(choice: ToolChoice): ChatRequestSpec = apply { toolChoice = choice }

    /** 注册工具调用拦截器。 */
    fun inspect(block: ToolInspector.() -> Unit): ChatRequestSpec = apply {
        val inspector = this.inspector ?: ToolInspector().also { this.inspector = it }
        inspector.block()
    }

    /**
     * 注册 token 用量回调：请求开 `stream_options.include_usage`，末尾帧带回 `usage` 时触发。
     */
    fun onUsage(block: suspend (ChatUsage) -> Unit): ChatRequestSpec = apply { usageHandler = block }

    /**
     * 流式对话：逐段产出模型文本增量。
     *
     * 冷流、单收集者语义；取消收集即取消底层请求。工具调用轮次不会以文本产出，
     * 只通过 [inspect] 注册的处理器暴露。
     */
    fun stream(): Flow<String> = flow {
        val history = buildList {
            addAll(extraMessages)
            systemPrompt?.let { add(ChatMessage.System(it)) }
            if (userParts.isNotEmpty()) add(ChatMessage.User(userParts))
        }.toMutableList()
        if (history.isEmpty()) throw ChatException(400, "对话请求没有消息")
        converse(history, this)
    }

    /** 阻塞语义的便捷入口：收集整条流并拼接。 */
    suspend fun text(): String {
        val builder = StringBuilder()
        stream().collect { builder.append(it) }
        return builder.toString()
    }

    /** agent 循环：流式请求一轮，有工具调用就执行并续跑。 */
    private suspend fun converse(
        history: MutableList<ChatMessage>,
        collector: FlowCollector<String>,
    ) {
        var round = 0
        while (true) {
            val (content, toolCalls) = streamOnce(history, collector)
            if (toolCalls.isEmpty()) {
                history += ChatMessage.Assistant(content.takeIf { it.isNotEmpty() })
                return
            }
            history += ChatMessage.Assistant(content.takeIf { it.isNotEmpty() }, toolCalls)
            for (call in toolCalls) {
                history += ChatMessage.ToolResult(call.id, call.name, invokeTool(call))
            }
            if (++round >= settings.maxToolRounds) {
                Log.warn("工具调用轮次达到上限 ${settings.maxToolRounds}，停止续跑", tag = "Chat")
                return
            }
        }
    }

    /** 发一轮流式请求，产出文本增量并返回本轮完整内容 + 工具调用。 */
    private suspend fun streamOnce(
        history: List<ChatMessage>,
        collector: FlowCollector<String>,
    ): Pair<String, List<ToolCall>> {
        val body = ChatProtocol.buildRequest(settings, history, tools, toolChoice)
        val content = StringBuilder()
        val toolCalls = ToolCallAccumulator()
        var usage: ChatUsage? = null
        try {
            withTimeout(settings.timeoutSeconds.seconds) {
                postStream(body)
                    .toEventSourceFrames()
                    .mapNotNull { sseDataLine(it) }
                    .takeWhile { it != STREAM_DONE }
                    .collect { data ->
                        val chunk = chatJson.decodeFromString<ChatCompletionChunk>(data)
                        chunk.usage?.let { usage = it }
                        val delta = chunk.choices.firstOrNull()?.delta ?: return@collect
                        delta.content?.takeIf { it.isNotEmpty() }?.let {
                            content.append(it)
                            collector.emit(it)
                        }
                        delta.toolCalls?.forEach { toolCalls.accept(it) }
                    }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChatException) {
            throw e
        } catch (e: Throwable) {
            throw ChatException(502, "调用大模型失败：${e.message}")
        }
        usage?.let { usageHandler?.invoke(it) }
        return content.toString() to toolCalls.build()
    }

    /** 发一次流式 POST，把响应体切成字节块。 */
    private fun postStream(body: JsonObject): Flow<ByteArray> = flow {
        val url = settings.baseUrl.trimEnd('/') + CHAT_COMPLETIONS_PATH
        val response = llmHttpClient.preparePost(url) {
            header(HttpHeaders.Authorization, "Bearer ${settings.apiKey}")
            header(HttpHeaders.Accept, ContentType.Text.EventStream.toString())
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }.execute()

        if (!response.status.isSuccess()) {
            val text = runCatching { response.bodyAsText() }.getOrDefault("")
            throw ChatException(
                response.status.value,
                "上游返回 ${response.status.value}：${text.take(500)}",
            )
        }

        val channel = response.bodyAsChannel()
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        while (true) {
            val read = channel.readAvailable(buffer, 0, buffer.size)
            if (read <= 0) break
            emit(buffer.copyOf(read))
        }
    }

    /** 执行一次工具调用，after/before 拦截点均在此处内联。 */
    private suspend fun invokeTool(call: ToolCall): String {
        val tool = tools.firstOrNull { it.name == call.name }
            ?: return "未知工具 ${call.name}；可用工具：${tools.joinToString { it.name }}"
        val arguments = runCatching { chatJson.parseToJsonElement(call.arguments.ifBlank { "{}" }).jsonObject }
            .getOrElse { return "工具 ${call.name} 参数解析失败：${it.message}" }

        val entry = ToolEvent.Entry(call, tool, arguments)
        inspector?.before(entry)
        entry.throwable?.let { throw it }
        entry.cancelled?.let { return it }

        val exit = try {
            ToolEvent.Exit(call, tool, entry.arguments, tool.call(entry.arguments), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            ToolEvent.Exit(call, tool, entry.arguments, null, e)
        }
        inspector?.after(exit)
        exit.throwable?.let { throw it }
        return exit.result ?: "工具 ${call.name} 执行失败：${exit.error?.message ?: "未知错误"}"
    }
}
