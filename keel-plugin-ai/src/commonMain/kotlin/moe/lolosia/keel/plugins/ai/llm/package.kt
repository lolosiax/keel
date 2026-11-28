package moe.lolosia.keel.plugins.ai.llm

import io.ktor.client.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** OpenAI 兼容的 chat completions 路径（相对 [LlmSettings.baseUrl]）。 */
internal const val CHAT_COMPLETIONS_PATH: String = "/chat/completions"

/** 流式响应结束哨兵帧。 */
internal const val STREAM_DONE: String = "[DONE]"

/** 读响应体的缓冲区大小。 */
internal const val STREAM_BUFFER_SIZE = 8192

/** 解析流式响应体用的共享 Json 实例。 */
internal val chatJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

/**
 * 进程内共享的 HTTP 客户端（每个插件运行时一份）。
 *
 * 引擎由各目标提供：Windows 用 WinHTTP，Linux 用 libcurl。
 */
internal val llmHttpClient: HttpClient by lazy { createHttpClient() }

/** 创建目标平台的引擎；只有各平台的 actual 能看到引擎依赖。 */
internal expect fun createHttpClient(): HttpClient

/**
 * 把字节流切成 SSE 帧（以空行为界）。
 */
internal fun Flow<ByteArray>.toEventSourceFrames(): Flow<ByteArray> = flow {
    var pending = ByteArray(0)
    collect { chunk ->
        pending += chunk
        var start = 0
        while (true) {
            val end = indexOfFrameEnd(pending, start)
            if (end < 0) break
            emit(pending.copyOfRange(start, end))
            start = end + 2
        }
        if (start > 0) pending = pending.copyOfRange(start, pending.size)
    }
}

/** 从 [from] 起找第一个空行（`\n\n`），返回其起始下标；找不到返回 `-1`。 */
private fun indexOfFrameEnd(bytes: ByteArray, from: Int): Int {
    for (i in from until bytes.size - 1) {
        if (bytes[i] == '\n'.code.toByte() && bytes[i + 1] == '\n'.code.toByte()) return i
    }
    return -1
}

/** 从 SSE 帧里取 `data:` 行的内容；没有该行时返回 `null`。 */
internal fun sseDataLine(frame: ByteArray): String? =
    frame.decodeToString().lineSequence()
        .firstOrNull { it.startsWith("data:") }
        ?.removePrefix("data:")
        ?.trimStart()

/**
 * 把一个工具定义成 [ChatTool]。
 *
 * [block] 是 `suspend` 的，所以工具内部可以直接做网络 / 数据库 / 其他工具调用。
 */
fun tool(
    name: String,
    description: String,
    parameters: JsonObject,
    block: suspend (arguments: JsonObject) -> String,
): ChatTool = object : ChatTool {
    override val name: String get() = name
    override val description: String get() = description
    override val parameters: JsonObject get() = parameters
    override suspend fun call(arguments: JsonObject): String = block(arguments)
}

/** 把字节与 MIME 编成 OpenAI 多模态要求的 base64 data URL。 */
@OptIn(ExperimentalEncodingApi::class)
fun dataUrl(bytes: ByteArray, mime: String): String =
    "data:$mime;base64,${Base64.encode(bytes)}"

/** 按扩展名推断图片 MIME；未知时回退 `application/octet-stream`。 */
fun mimeOf(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    "bmp" -> "image/bmp"
    else -> "application/octet-stream"
}
