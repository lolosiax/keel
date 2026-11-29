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
 * 通过 [ChatClient.prompt] 获取；配置系统 / 用户提示词、图片、工具、记忆与拦截器后，
 * 由 [stream] 或 [call] 触发（冷流，收集才开始发请求）。
 */
class ChatRequestSpec internal constructor(
    private val settings: LlmSettings,
) {

    private var systemPrompt: String? = null
    private val userParts = mutableListOf<ContentPart>()
    private val mediaResources = mutableListOf<MediaResource>()
    private val extraMessages = mutableListOf<ChatMessage>()
    private val tools = mutableListOf<ChatTool>()
    private var toolChoice: ToolChoice = ToolChoice.Auto
    private var chatOptions: ChatOptions = ChatOptions()
    private var memory: ChatMemory? = null
    private var conversationId: String = ""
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

    /** 追加一个多模态输入源（延迟解析），见 [MediaResource]。 */
    fun media(resource: MediaResource): ChatRequestSpec = apply { mediaResources += resource }

    /** 追加显式历史消息（记忆接口之外的逃生口）。 */
    fun messages(list: List<ChatMessage>): ChatRequestSpec = apply { extraMessages += list }

    /** 注册可被模型调用的工具。 */
    fun tools(vararg tools: ChatTool): ChatRequestSpec = apply { this.tools += tools }

    /** 设置工具选择策略。 */
    fun toolChoice(choice: ToolChoice): ChatRequestSpec = apply { toolChoice = choice }

    /** 覆盖请求选项；多次调用按非空字段合并。 */
    fun options(options: ChatOptions): ChatRequestSpec = apply { chatOptions = chatOptions.merge(options) }

    /** 绑定会话记忆；对话结束或报错中断时由本请求回写。 */
    fun memory(memory: ChatMemory, conversationId: String): ChatRequestSpec = apply {
        this.memory = memory
        this.conversationId = conversationId
    }

    /** 注册工具调用拦截器。 */
    fun inspect(block: ToolInspector.() -> Unit): ChatRequestSpec = apply {
        val inspector = this.inspector ?: ToolInspector().also { this.inspector = it }
        inspector.block()
    }

    /**
     * 注册 token 用量回调：请求开 `stream_options.include_usage`，末尾帧带回 `usage` 时触发。
     *
     * 每个工具轮次各触发一次。
     */
    fun onUsage(block: suspend (ChatUsage) -> Unit): ChatRequestSpec = apply { usageHandler = block }

    /**
     * 流式对话：逐段产出模型文本增量。
     *
     * 冷流、单收集者语义；取消收集即取消底层请求。工具调用轮次不会以文本产出，
     * 只通过 [inspect] 注册的处理器暴露。
     */
    fun stream(): Flow<String> = flow { converseAll(this) }

    /** 阻塞语义的便捷入口：收集整条流并拼接。 */
    suspend fun text(): String {
        val builder = StringBuilder()
        stream().collect { builder.append(it) }
        return builder.toString()
    }

    /**
     * 阻塞语义的完整结果：跑完工具轮次后返回最终文本、结束原因与用量。
     *
     * 不向调用方逐段产出增量；需要增量时用 [stream]。
     */
    suspend fun call(): ChatResponse = converseAll(object : FlowCollector<String> {
        override suspend fun emit(value: String) = Unit
    })

    /** 组装历史、执行对话、按记忆契约回写。 */
    private suspend fun converseAll(collector: FlowCollector<String>): ChatResponse {
        val parts = if (mediaResources.isEmpty()) {
            userParts.toList()
        } else {
            userParts + mediaResources.map { it.resolve() }
        }
        val userMessage = parts.takeIf { it.isNotEmpty() }?.let { ChatMessage.User(it) }
        val memory = this.memory
        val history = buildList {
            memory?.let { addAll(it.load(conversationId)) }
            systemPrompt?.let { add(ChatMessage.System(it)) }
            addAll(extraMessages)
            userMessage?.let { add(it) }
        }.toMutableList()
        if (history.isEmpty()) throw ChatException(400, "对话请求没有消息")

        val recorded = mutableListOf<ChatMessage>()
        userMessage?.let { recorded += it }
        val response = try {
            converse(history, recorded, collector)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            persist(memory, recorded)
            throw e
        }
        persist(memory, recorded)
        return response
    }

    /** 记忆回写失败不打断已完成的对话。 */
    private suspend fun persist(memory: ChatMemory?, recorded: List<ChatMessage>) {
        if (memory == null || recorded.isEmpty()) return
        runCatching { memory.append(conversationId, recorded) }
            .onFailure { Log.warn("记忆回写失败：$conversationId（${it.message}）", tag = "Chat") }
    }

    /** agent 循环：流式请求一轮，有工具调用就执行并续跑。 */
    private suspend fun converse(
        history: MutableList<ChatMessage>,
        recorded: MutableList<ChatMessage>,
        collector: FlowCollector<String>,
    ): ChatResponse {
        var round = 0
        while (true) {
            val response = streamOnce(history, collector)
            if (response.toolCalls.isEmpty()) {
                response.content.takeIf { it.isNotEmpty() }?.let {
                    val assistant = ChatMessage.Assistant(it)
                    history += assistant
                    recorded += assistant
                }
                return response
            }
            val assistant = ChatMessage.Assistant(response.content.takeIf { it.isNotEmpty() }, response.toolCalls)
            history += assistant
            recorded += assistant
            for (call in response.toolCalls) {
                val result = invokeTool(call)
                val toolResult = ChatMessage.ToolResult(call.id, call.name, result)
                history += toolResult
                recorded += toolResult
            }
            if (++round >= settings.maxToolRounds) {
                Log.warn("工具调用轮次达到上限 ${settings.maxToolRounds}，停止续跑", tag = "Chat")
                return response
            }
        }
    }

    /** 发一轮流式请求，产出文本增量并返回本轮内容、工具调用与结束原因。 */
    private suspend fun streamOnce(
        history: List<ChatMessage>,
        collector: FlowCollector<String>,
    ): ChatResponse {
        val options = settings.toOptions().merge(chatOptions)
        val body = ChatProtocol.buildRequest(options, history, tools, toolChoice)
        val content = StringBuilder()
        val toolCalls = ToolCallAccumulator()
        var usage: ChatUsage? = null
        var finishReason: String? = null
        try {
            withTimeout(settings.timeoutSeconds.seconds) {
                postStream(body)
                    .toEventSourceFrames()
                    .mapNotNull { sseDataLine(it) }
                    .takeWhile { it != STREAM_DONE }
                    .collect { data ->
                        val chunk = chatJson.decodeFromString<ChatCompletionChunk>(data)
                        chunk.usage?.let { usage = it }
                        val choice = chunk.choices.firstOrNull() ?: return@collect
                        choice.finishReason?.let { finishReason = it }
                        val delta = choice.delta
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
        return ChatResponse(content.toString(), toolCalls.build(), finishReason, usage)
    }

    /** 发一次流式 POST，把响应体切成字节块。 */
    private fun postStream(body: JsonObject): Flow<ByteArray> = flow {
        val path = settings.completionsPath.ifBlank { CHAT_COMPLETIONS_PATH }
        val url = settings.baseUrl.trimEnd('/') + "/" + path.trimStart('/')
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
