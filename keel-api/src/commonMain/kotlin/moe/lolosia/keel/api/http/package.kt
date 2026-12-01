package moe.lolosia.keel.api.http

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.KSerializer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.web.ApiException
import moe.lolosia.keel.api.web.ApiResult
import moe.lolosia.keel.classpath.ClasspathResource

/** 出站请求默认超时。 */
val DEFAULT_TIMEOUT: Duration = 14.seconds

/** 日志里单条载荷与 URL 的最大长度。 */
private const val LOG_LIMIT = 200

/** multipart 文件 part 的默认 MIME。 */
internal const val DEFAULT_CONTENT_TYPE = "application/octet-stream"

/**
 * 流式读取的默认块大小。
 *
 * Host 每写完一块才回执，所以块越大往返越少、吞吐越高；代价是 Host 侧会多占一块内存。
 * 256 KiB ~ 1 MiB 是文件上行的合理区间。
 */
internal const val DEFAULT_BUFFER_SIZE = 1024 * 1024

private val httpJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
}

/** 把字节直接当成请求体；只适合小体量内容。 */
fun ByteArray.asBody(): HttpBody = HttpBody.Bytes(this)

/** 把分块流当成请求体；Host 边拉边发，不整包进内存。 */
fun Flow<ByteArray>.asBody(): HttpBody = HttpBody.Chunks(this)

/** 把 classpath / `.keel` 包内资源排成分块流，单块不超过 [bufferSize]。 */
fun ClasspathResource.asChunks(bufferSize: Int = DEFAULT_BUFFER_SIZE): Flow<ByteArray> = flow {
    val buffer = ByteArray(bufferSize)
    while (true) {
        val read = read(buffer, 0, buffer.size)
        if (read <= 0) break
        emit(buffer.copyOf(read))
    }
}

/**
 * 向外部服务发起 GET，并把响应体反序列化为 [T]。
 *
 * [T] 为 `Unit` 时只消费响应体，为 `Flow<ByteArray>` 时按字节块流式返回，
 * 其余类型按 JSON 解析。[rawResponse] 为 false 时先按 `{code,msg,data}` 信封解包。
 */
suspend inline fun <reified T> WebClient.get(
    baseUrl: String,
    url: String,
    query: Map<String, List<String>>? = null,
    rawResponse: Boolean = false,
    ctx: SessionIdProvider? = null,
    sessionId: String? = null,
    headers: Map<String, String> = emptyMap(),
    timeout: Duration = DEFAULT_TIMEOUT,
    noLog: Boolean = false,
): T = dispatch<T>(
    method = "GET",
    baseUrl = baseUrl,
    url = url,
    query = query,
    body = HttpBody.Empty,
    rawResponse = rawResponse,
    sessionId = sessionId ?: ctx?.sessionId,
    headers = headers,
    timeout = timeout,
    noLog = noLog,
)

/**
 * 向外部服务发起 POST，并把响应体反序列化为 [T]。
 *
 * 参数语义与 [get] 相同；[body] 为 null 表示不携带请求体。
 */
suspend inline fun <reified T> WebClient.post(
    baseUrl: String,
    url: String,
    body: JsonElement? = null,
    rawResponse: Boolean = false,
    ctx: SessionIdProvider? = null,
    sessionId: String? = null,
    headers: Map<String, String> = emptyMap(),
    timeout: Duration = DEFAULT_TIMEOUT,
    noLog: Boolean = false,
): T = post(
    baseUrl = baseUrl,
    url = url,
    body = body?.let { HttpBody.Bytes(it.toString().encodeToByteArray()) } ?: HttpBody.Empty,
    rawResponse = rawResponse,
    ctx = ctx,
    sessionId = sessionId,
    headers = headers,
    timeout = timeout,
    noLog = noLog,
)

/**
 * 向外部服务发起 POST，请求体由 [HttpBody] 提供。
 *
 * 文件 / 大文本请用 [HttpBody.Chunks] 或 [HttpBody.Form]，插件不会把内容读进内存。
 */
suspend inline fun <reified T> WebClient.post(
    baseUrl: String,
    url: String,
    body: HttpBody,
    rawResponse: Boolean = false,
    ctx: SessionIdProvider? = null,
    sessionId: String? = null,
    headers: Map<String, String> = emptyMap(),
    timeout: Duration = DEFAULT_TIMEOUT,
    noLog: Boolean = false,
): T = dispatch<T>(
    method = "POST",
    baseUrl = baseUrl,
    url = url,
    query = null,
    body = body,
    rawResponse = rawResponse,
    sessionId = sessionId ?: ctx?.sessionId,
    headers = headers,
    timeout = timeout,
    noLog = noLog,
)

/**
 * 向外部服务发起 PUT，并把响应体反序列化为 [T]。
 *
 * 参数语义与 [post] 相同。
 */
suspend inline fun <reified T> WebClient.put(
    baseUrl: String,
    url: String,
    body: JsonElement? = null,
    rawResponse: Boolean = false,
    ctx: SessionIdProvider? = null,
    sessionId: String? = null,
    headers: Map<String, String> = emptyMap(),
    timeout: Duration = DEFAULT_TIMEOUT,
    noLog: Boolean = false,
): T = put(
    baseUrl = baseUrl,
    url = url,
    body = body?.let { HttpBody.Bytes(it.toString().encodeToByteArray()) } ?: HttpBody.Empty,
    rawResponse = rawResponse,
    ctx = ctx,
    sessionId = sessionId,
    headers = headers,
    timeout = timeout,
    noLog = noLog,
)

/** 向外部服务发起 PUT，请求体由 [HttpBody] 提供。 */
suspend inline fun <reified T> WebClient.put(
    baseUrl: String,
    url: String,
    body: HttpBody,
    rawResponse: Boolean = false,
    ctx: SessionIdProvider? = null,
    sessionId: String? = null,
    headers: Map<String, String> = emptyMap(),
    timeout: Duration = DEFAULT_TIMEOUT,
    noLog: Boolean = false,
): T = dispatch<T>(
    method = "PUT",
    baseUrl = baseUrl,
    url = url,
    query = null,
    body = body,
    rawResponse = rawResponse,
    sessionId = sessionId ?: ctx?.sessionId,
    headers = headers,
    timeout = timeout,
    noLog = noLog,
)

/**
 * 发起请求并只返回「状态码 + 原始字节」，非 2xx 不抛异常。
 *
 * 适合下载封面、OSS 秒传这类不按 JSON 信封返回的接口。
 */
suspend fun WebClient.requestBytes(
    method: String,
    baseUrl: String,
    url: String,
    body: HttpBody = HttpBody.Empty,
    headers: Map<String, String> = emptyMap(),
    timeout: Duration = DEFAULT_TIMEOUT,
    noLog: Boolean = false,
): Pair<Int, ByteArray> {
    val response = send(method, baseUrl, url, null, body, null, headers, timeout, noLog)
    try {
        return response.status to readAll(response)
    } finally {
        response.close()
    }
}

/**
 * 发起请求并返回「状态码 + 响应头 + 原始字节」。
 *
 * 与 [requestBytes] 的区别是保留响应头（CDN 回源要读自定义头）。
 */
suspend fun WebClient.requestWithHeaders(
    method: String,
    baseUrl: String,
    url: String,
    body: HttpBody = HttpBody.Empty,
    headers: Map<String, String> = emptyMap(),
    timeout: Duration = DEFAULT_TIMEOUT,
    noLog: Boolean = false,
): RawResponse {
    val response = send(method, baseUrl, url, null, body, null, headers, timeout, noLog)
    try {
        return RawResponse(
            status = response.status,
            headers = response.headers,
            body = readAll(response),
        )
    } finally {
        response.close()
    }
}

/**
 * 连接外部服务的 SSE 接口。
 *
 * [raw] 为 false 时走两步握手：先 POST 同路径（带 `X-Upgrade: event-source`）换取
 * 会话 id，再以 `?eventSourceId=` 发起 GET；[raw] 为 true 时直接连接 `baseUrl + url`。
 */
suspend fun WebClient.eventSource(
    baseUrl: String,
    url: String,
    body: JsonElement? = null,
    raw: Boolean = false,
    ctx: SessionIdProvider? = null,
    sessionId: String? = null,
    headers: Map<String, String> = emptyMap(),
    rawResponse: Boolean = false,
    noLog: Boolean = false,
): SseSession {
    val auth = sessionId ?: ctx?.sessionId
    var id: String? = null
    if (!raw) {
        id = post<String>(
            baseUrl = baseUrl,
            url = url,
            body = body,
            rawResponse = rawResponse,
            sessionId = auth,
            headers = headers + ("X-Upgrade" to "event-source"),
            noLog = noLog,
        )
    }

    val target = if (raw) "$baseUrl$url" else appendQuery("$baseUrl$url", "eventSourceId", id.orEmpty())
    val merged = headers + ("Accept" to "text/event-stream")
    val response = request(
        WebRequest(
            url = target,
            method = "GET",
            headers = merged,
            timeoutMillis = 0,
            maxBytes = 0,
            followRedirects = false,
        ),
    )
    if (response.status !in 200..299) {
        val error = response.error("GET", target, noLog)
        response.close()
        throw error
    }
    if (!noLog) Log.info("事件流已连接: ${target.hideQuery()}", tag = "Http")

    val remoteId = id
    return object : SseSession {
        override val id: String? = remoteId
        override val flow: Flow<SseEvent> = response.body.toSseEvents()
        override fun close() {
            response.close()
        }
    }
}

/**
 * 连接外部服务的 WebSocket 接口。
 *
 * [raw] 为 false 时先 POST 同路径（带 `X-Upgrade: websocket`）换取会话 id，
 * 再以 `?websocketId=` 建连；[raw] 为 true 时直接连接 `baseUrl + url`（http 自动换成 ws）。
 */
suspend fun WebClient.ws(
    baseUrl: String,
    url: String,
    body: JsonElement? = null,
    raw: Boolean = false,
    ctx: SessionIdProvider? = null,
    sessionId: String? = null,
    headers: Map<String, String> = emptyMap(),
    rawResponse: Boolean = false,
    noLog: Boolean = false,
): WebSocketConnection {
    val auth = sessionId ?: ctx?.sessionId
    var id: String? = null
    if (!raw) {
        id = post<String>(
            baseUrl = baseUrl,
            url = url,
            body = body,
            rawResponse = rawResponse,
            sessionId = auth,
            headers = headers + ("X-Upgrade" to "websocket"),
            noLog = noLog,
        )
    }

    val wsBase = baseUrl.replaceFirst("http", "ws")
    val target = if (raw) "$wsBase$url" else appendQuery("$wsBase$url", "websocketId", id.orEmpty())
    val connection = openWebSocket(WebSocketRequest(url = target, headers = headers, timeoutMillis = 0))
    val remoteId = id
    return object : WebSocketConnection {
        override val id: String? = remoteId
        override val flow: Flow<WsEvent> = connection.flow
        override fun send(event: String, data: JsonElement?) = connection.send(event, data)
        override fun close() = connection.close()
        override suspend fun await() = connection.await()
    }
}

/** 按 [T] 的形态分流：`Unit` 只消费响应体，`Flow` 走字节流，其余按 JSON 反序列化。 */
@PublishedApi
@Suppress("UNCHECKED_CAST")
internal suspend inline fun <reified T> WebClient.dispatch(
    method: String,
    baseUrl: String,
    url: String,
    query: Map<String, List<String>>?,
    body: HttpBody,
    rawResponse: Boolean,
    sessionId: String?,
    headers: Map<String, String>,
    timeout: Duration,
    noLog: Boolean,
): T {
    if (T::class == Unit::class) {
        dispatchUnit(method, baseUrl, url, query, body, sessionId, headers, timeout, noLog)
        return Unit as T
    }
    if (T::class == Flow::class) {
        return dispatchBytes(method, baseUrl, url, query, body, sessionId, headers, timeout, noLog) as T
    }
    return dispatchTyped(
        method, baseUrl, url, query, body, rawResponse, sessionId, headers, timeout, noLog,
        serializer<T>(),
    )
}

/** 发请求并只消费响应体。 */
@PublishedApi
internal suspend fun WebClient.dispatchUnit(
    method: String,
    baseUrl: String,
    url: String,
    query: Map<String, List<String>>?,
    body: HttpBody,
    sessionId: String?,
    headers: Map<String, String>,
    timeout: Duration,
    noLog: Boolean,
) {
    val response = send(method, baseUrl, url, query, body, sessionId, headers, timeout, noLog)
    try {
        if (response.status !in 200..299) throw response.error(method, url, noLog)
        val text = readAll(response).decodeToString()
        if (!noLog) Log.info("出站响应: $method ${url.hideQuery()} - ${response.status} - ${text.s200()}", tag = "Http")
    } finally {
        response.close()
    }
}

/** 发请求并把响应体作为字节块流返回。 */
@PublishedApi
internal fun WebClient.dispatchBytes(
    method: String,
    baseUrl: String,
    url: String,
    query: Map<String, List<String>>?,
    body: HttpBody,
    sessionId: String?,
    headers: Map<String, String>,
    timeout: Duration,
    noLog: Boolean,
): Flow<ByteArray> = flow {
    val response = send(method, baseUrl, url, query, body, sessionId, headers, timeout, noLog)
    try {
        if (response.status !in 200..299) throw response.error(method, url, noLog)
        emitAll(response.body)
    } finally {
        response.close()
    }
}

/** 发请求并按信封或原样把响应体反序列化成 [T]。 */
@PublishedApi
internal suspend fun <T> WebClient.dispatchTyped(
    method: String,
    baseUrl: String,
    url: String,
    query: Map<String, List<String>>?,
    body: HttpBody,
    rawResponse: Boolean,
    sessionId: String?,
    headers: Map<String, String>,
    timeout: Duration,
    noLog: Boolean,
    deserializer: KSerializer<T>,
): T {
    val response = send(method, baseUrl, url, query, body, sessionId, headers, timeout, noLog)
    try {
        if (response.status !in 200..299) throw response.error(method, url, noLog)
        val text = readAll(response).decodeToString()
        if (!noLog) Log.info("出站响应: $method ${url.hideQuery()} - ${response.status} - ${text.s200()}", tag = "Http")
        return decodeBody(text, rawResponse, deserializer)
    } finally {
        response.close()
    }
}

/** 组装并执行一次请求；状态码由调用方判定。 */
@PublishedApi
internal suspend fun WebClient.send(
    method: String,
    baseUrl: String,
    url: String,
    query: Map<String, List<String>>?,
    body: HttpBody,
    sessionId: String?,
    headers: Map<String, String>,
    timeout: Duration,
    noLog: Boolean,
): WebResponse {
    val target = buildUrl(baseUrl, url, query)
    val merged = LinkedHashMap<String, String>()
    merged.putAll(headers)
    if (body is HttpBody.Bytes && !merged.containsKey("Content-Type")) {
        merged["Content-Type"] = "application/json"
    }
    sessionId?.takeIf { it.isNotEmpty() }?.let { merged["Authorization"] = "Bearer $it" }
    if (!noLog) Log.info("出站请求: $method ${target.hideQuery()}", tag = "Http")
    return request(
        WebRequest(
            url = target,
            method = method,
            headers = merged,
            body = body,
            timeoutMillis = timeout.inWholeMilliseconds,
        ),
    )
}

/** 读完整响应体。 */
@PublishedApi
internal suspend fun readAll(response: WebResponse): ByteArray {
    val chunks = response.body.toList()
    val out = ByteArray(chunks.sumOf { it.size })
    var position = 0
    for (chunk in chunks) {
        chunk.copyInto(out, position)
        position += chunk.size
    }
    return out
}

/** 非 2xx：优先取信封里的 `msg`，取不到就用原文。 */
private suspend fun WebResponse.error(method: String, url: String, noLog: Boolean): ApiException {
    val text = runCatching { readAll(this).decodeToString() }.getOrDefault("")
    if (!noLog) {
        Log.warn(
            "出站响应失败: $method ${url.hideQuery()} - $status - ${text.s200()}",
            tag = "Http",
        )
    }
    return ApiException(status, envelopeMessage(text) ?: text.s200())
}

/** 按 `rawResponse` 决定是否解 `{code,msg,data}` 信封。 */
private fun <T> decodeBody(text: String, rawResponse: Boolean, deserializer: KSerializer<T>): T {
    if (rawResponse) return httpJson.decodeFromString(deserializer, text)
    val envelope = httpJson.decodeFromString(ApiResult.serializer(deserializer), text)
    if (envelope.code != 0 && envelope.code != 200) {
        throw ApiException(502, "${envelope.msg}, 错误代码: ${envelope.code}")
    }
    @Suppress("UNCHECKED_CAST")
    return envelope.data as T
}

private fun envelopeMessage(text: String): String? = runCatching {
    httpJson.decodeFromString(ApiResult.serializer(JsonElement.serializer()), text).msg
}.getOrNull()?.ifBlank { null }

private fun buildUrl(baseUrl: String, url: String, query: Map<String, List<String>>?): String {
    val raw = baseUrl + url
    if (query.isNullOrEmpty()) return raw
    val out = StringBuilder(raw)
    var first = !raw.contains('?')
    query.forEach { (name, values) ->
        values.forEach { value ->
            out.append(if (first) '?' else '&')
            first = false
            out.append(encodeQuery(name)).append('=').append(encodeQuery(value))
        }
    }
    return out.toString()
}

private fun appendQuery(url: String, name: String, value: String): String {
    val separator = if (url.contains('?')) '&' else '?'
    return "$url$separator${encodeQuery(name)}=${encodeQuery(value)}"
}

/** 最小 percent-encoding：只保留 RFC 3986 unreserved 字符。 */
private fun encodeQuery(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
        val code = byte.toInt() and 0xFF
        val ch = code.toChar()
        if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
            append(ch)
        } else {
            append('%')
            append(HEX[code shr 4])
            append(HEX[code and 0x0F])
        }
    }
}

private const val HEX = "0123456789ABCDEF"

private fun String.hideQuery(): String = substringBefore('?')

private fun String.s200(): String =
    if (length > LOG_LIMIT) take(LOG_LIMIT) + "...(${length - LOG_LIMIT} more)" else this

/** 把字节流切成 SSE 帧（以空行为界）。 */
internal fun Flow<ByteArray>.toSseFrames(): Flow<ByteArray> = flow {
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

private fun indexOfFrameEnd(bytes: ByteArray, from: Int): Int {
    for (index in from until bytes.size - 1) {
        if (bytes[index] == LF && bytes[index + 1] == LF) return index
    }
    return -1
}

private const val LF: Byte = 10

/** SSE 帧 → [SseEvent]；注释帧与空 data 帧丢弃。 */
internal fun Flow<ByteArray>.toSseEvents(): Flow<SseEvent> =
    toSseFrames().mapNotNull { frame ->
        if (frame.isEmpty() || frame[0] == ':'.code.toByte()) return@mapNotNull null
        var event = "message"
        val data = StringBuilder()
        frame.decodeToString().lineSequence().forEach { line ->
            when {
                line.startsWith("event:") -> event = line.substringAfter(':').trim()
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.substringAfter(':').trimStart())
                }
            }
        }
        if (data.isEmpty()) return@mapNotNull null
        val text = data.toString()
        val parsed = runCatching { httpJson.parseToJsonElement(text) }.getOrNull() ?: JsonPrimitive(text)
        SseEvent(event, parsed)
    }
