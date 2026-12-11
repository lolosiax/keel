package moe.lolosia.keel.api.worker

import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.http.*
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.web.ApiException
import moe.lolosia.keel.api.wire.BinaryFrame

/**
 * JVM 调试运行时插件侧的 [WebClient] 实现。
 *
 * 与 Native 的 `PluginWebClient` 同一套线协议：
 * 每次请求在 Host 侧登记会话，响应体通过长轮询拉取；上行按「字面量段 + 流式段」推送，
 * Host 把每块写进连接后才回执。
 *
 * 差异只在调用方式：JVM 的 [JvmHostLink] 是阻塞字节通道，控制面请求统一走
 * [JvmHostLink.requestAsync]（IO 线程），避免阻塞 Worker 事件循环。
 */
internal object JvmWebClient : WebClient {

    /** 控制面请求的应答上限；`pending` 由 Host 主动回，所以这里只需要覆盖传输。 */
    private val PULL_TIMEOUT = 40.seconds

    /** 打开会话 / 建连的上限；Host 登记会话后立即回包。 */
    private val OPEN_TIMEOUT = 15.seconds

    /** 单块上行的回执上限：对端慢时 Host 需要时间把前面的数据写出去。 */
    private val UPLOAD_TIMEOUT = 5.minutes

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    override suspend fun request(request: WebRequest): WebResponse {
        requireHttpUrl(request.url)
        val body = prepareBody(request.body)
        val streamId = try {
            openFetch(request, body)
        } catch (e: Throwable) {
            body.cancel()
            throw e
        }
        body.start(streamId)
        val head = try {
            awaitHead(streamId)
        } catch (e: Throwable) {
            body.cancel()
            closeFetch(streamId)
            throw e
        }
        return Response(head.meta.status, head.meta.headers, head.body, streamId, body)
    }

    override suspend fun openWebSocket(request: WebSocketRequest): WebSocketConnection {
        if (!request.url.startsWith("ws://") && !request.url.startsWith("wss://")) {
            throw ApiException(400, "出站 WebSocket 只支持 ws / wss：${request.url}")
        }
        val streamId = try {
            val reply = callHostAsync(
                HostSubjects.HTTP_WS_OPEN,
                ServiceWire.encode(
                    HttpWsOpenRequest.serializer(),
                    HttpWsOpenRequest(request.url, request.headers, request.timeoutMillis),
                ),
                OPEN_TIMEOUT,
            )
            ServiceWire.decode(HttpWsOpenReply.serializer(), reply).streamId
        } catch (e: Throwable) {
            throw ApiException(502, e.message ?: "建立 WebSocket 失败")
        }
        return WsConnection(streamId)
    }

    /** 登记出站请求；返回会话的响应 streamId。 */
    private suspend fun openFetch(request: WebRequest, body: Prepared): String {
        val segments = body.segments
        val payload = ServiceWire.encode(
            HttpFetchRequest.serializer(),
            HttpFetchRequest(
                url = request.url,
                method = request.method,
                headers = request.headers,
                bodySegments = segments,
                contentType = body.contentType,
                timeoutMillis = request.timeoutMillis,
                maxBytes = request.maxBytes,
                followRedirects = request.followRedirects,
            ),
        )
        return try {
            val reply = callHostAsync(HostSubjects.HTTP_FETCH_OPEN, payload, OPEN_TIMEOUT)
            ServiceWire.decode(HttpFetchOpenReply.serializer(), reply).streamId
        } catch (e: Throwable) {
            throw ApiException(502, e.message ?: "出站请求失败")
        }
    }

    /** 等第一次带回状态码 / 响应头的结果；`pending` 时继续拉。 */
    private suspend fun awaitHead(streamId: String): FetchPull {
        while (true) {
            val reply = pullFetch(streamId)
            if (reply.error) {
                throw ApiException(reply.meta.status.takeIf { it > 0 } ?: 502, reply.meta.message)
            }
            if (reply.head || reply.eof) return reply
        }
    }

    private suspend fun pullFetch(streamId: String): FetchPull {
        val reply = callHostAsync(
            HostSubjects.HTTP_FETCH_PULL,
            ServiceWire.encode(HttpFetchPullRequest.serializer(), HttpFetchPullRequest(streamId)),
            PULL_TIMEOUT,
        )
        val frame = BinaryFrame.decode(reply)
        val meta = if (frame.meta.isEmpty()) {
            HttpFetchPullMeta()
        } else {
            runCatching { ServiceWire.decode(HttpFetchPullMeta.serializer(), frame.meta) }
                .getOrDefault(HttpFetchPullMeta())
        }
        return FetchPull(frame.flags, meta, frame.body)
    }

    /** 一次拉取结果；响应体是原始字节，控制字段才走 CBOR。 */
    private class FetchPull(
        val flags: Int,
        val meta: HttpFetchPullMeta,
        val body: ByteArray,
    ) {
        val head: Boolean get() = flags and BinaryFrame.FLAG_HEAD != 0
        val eof: Boolean get() = flags and BinaryFrame.FLAG_EOF != 0
        val pending: Boolean get() = flags and BinaryFrame.FLAG_PENDING != 0
        val truncated: Boolean get() = flags and BinaryFrame.FLAG_TRUNCATED != 0
        val error: Boolean get() = flags and BinaryFrame.FLAG_ERROR != 0
    }

    internal fun closeFetch(streamId: String) {
        runCatching {
            JvmHostLink.post(
                HostSubjects.HTTP_FETCH_CLOSE,
                ServiceWire.encode(HttpFetchCloseRequest.serializer(), HttpFetchCloseRequest(streamId)),
            )
        }
    }

    private fun requireHttpUrl(url: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw ApiException(400, "出站请求只支持 http / https：$url")
        }
    }

    /** 控制面请求：走 IO 线程阻塞等待 Host 应答；超时给 504。 */
    private suspend fun callHostAsync(subject: Long, payload: ByteArray, timeout: kotlin.time.Duration): ByteArray =
        withHostTimeout(timeout) { JvmHostLink.requestAsync(subject, payload) }

    private suspend fun <T> withHostTimeout(timeout: kotlin.time.Duration, block: suspend () -> T): T =
        kotlinx.coroutines.withTimeout(timeout) { block() }

    // ——— 请求体：分段 + 生产者 ———

    /** 一个待推送的流式段。 */
    private class Upload(val id: String, val chunks: Flow<ByteArray>)

    /**
     * 拆分后的请求体。
     *
     * [segments] 在 OPEN 时一次性发给 Host；[uploads] 在会话建立后才启动推送，
     * 避免 Host 还没登记会话就收到内容。
     */
    private class Prepared(val segments: List<HttpBodySegment>, val contentType: String?) {

        val uploads = mutableListOf<Upload>()
        private val jobs = mutableListOf<Job>()

        fun start(streamId: String) {
            val scope = JvmWorker.scope
            uploads.forEach { upload -> jobs += scope.launch { pump(upload) } }
            if (uploads.isNotEmpty()) {
                Log.debug("出站请求体流式上行已启动（stream=$streamId，段数=${uploads.size}）", tag = "Http")
            }
        }

        fun cancel() {
            jobs.forEach { it.cancel() }
            jobs.clear()
        }

        private suspend fun pump(upload: Upload) {
            try {
                upload.chunks.collect { chunk ->
                    if (chunk.isEmpty()) return@collect
                    push(upload.id, chunk, eof = false, error = "")
                }
                push(upload.id, ByteArray(0), eof = true, error = "")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 通知 Host 提前结束该段，否则它会一直等下一块
                runCatching { push(upload.id, ByteArray(0), eof = true, error = e.message ?: "上行失败") }
                Log.warn("出站请求体推送失败：${e.message}", tag = "Http")
            }
        }

        private suspend fun push(id: String, bytes: ByteArray, eof: Boolean, error: String) {
            val meta = ServiceWire.encode(
                HttpUploadPushMeta.serializer(),
                HttpUploadPushMeta(uploadId = id, error = error),
            )
            // 内容走原始字节段：进 CBOR 的话 K/N 上只有 ~1 MB/s
            val payload = BinaryFrame.encode(if (eof) BinaryFrame.FLAG_EOF else 0, meta, bytes)
            callHostAsync(HostSubjects.HTTP_UPLOAD_PUSH, payload, UPLOAD_TIMEOUT)
        }

        private suspend fun callHostAsync(subject: Long, payload: ByteArray, timeout: kotlin.time.Duration) {
            JvmWebClient.callHostAsync(subject, payload, timeout)
        }
    }

    private fun prepareBody(body: HttpBody): Prepared = when (body) {
        HttpBody.Empty -> Prepared(emptyList(), null)

        is HttpBody.Bytes -> {
            // 一次性内存体也走流式段：避免大块字节进 CBOR
            val upload = Upload(nextUploadId(), flow { emit(body.bytes) })
            Prepared(listOf(HttpBodySegment(uploadId = upload.id, size = body.bytes.size.toLong())), null)
                .also { it.uploads += upload }
        }

        is HttpBody.Chunks -> {
            val upload = Upload(nextUploadId(), body.chunks)
            Prepared(listOf(HttpBodySegment(uploadId = upload.id)), null)
                .also { it.uploads += upload }
        }

        is HttpBody.Form -> multipart(body.data)
    }

    /** 把 [FormData] 编成 multipart 分段：字段内联，文件走流式段。 */
    private fun multipart(data: FormData): Prepared {
        val boundary = "----keel${Random.nextLong().toULong().toString(16)}"
        val segments = mutableListOf<HttpBodySegment>()
        val uploads = mutableListOf<Upload>()

        fun literal(text: String) {
            segments += HttpBodySegment(bytes = text.encodeToByteArray())
        }

        data.fields.forEach { field ->
            field.values.forEach { value ->
                literal(
                    buildString {
                        append("--").append(boundary).append(CRLF)
                        append("Content-Disposition: form-data; name=\"").append(escape(field.name))
                        append("\"").append(CRLF).append(CRLF)
                        append(value).append(CRLF)
                    },
                )
            }
        }

        data.files.forEach { file ->
            literal(
                buildString {
                    append("--").append(boundary).append(CRLF)
                    append("Content-Disposition: form-data; name=\"").append(escape(file.name))
                    append("\"; filename=\"").append(escape(file.fileName)).append("\"").append(CRLF)
                    append("Content-Type: ").append(file.contentType).append(CRLF).append(CRLF)
                },
            )
            val upload = Upload(nextUploadId(), file.chunks)
            uploads += upload
            segments += HttpBodySegment(uploadId = upload.id, size = file.size)
            literal(CRLF)
        }

        literal("--$boundary--$CRLF")
        return Prepared(segments, "multipart/form-data; boundary=$boundary").also { it.uploads += uploads }
    }

    private const val CRLF = "\r\n"

    /** 引号与换行会破坏 `Content-Disposition`，统一转义掉。 */
    private fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", " ").replace("\n", " ")

    private var uploadSeq = 0L

    private fun nextUploadId(): String = "u${++uploadSeq}"

    /** 响应体按需拉取；收集结束或取消都会关闭 Host 会话与上行推送。 */
    private class Response(
        override val status: Int,
        override val headers: Map<String, String>,
        private val first: ByteArray,
        private val streamId: String,
        private val uploads: Prepared,
    ) : WebResponse {

        @Volatile
        private var closed = false

        @Volatile
        private var truncatedFlag = false

        override val truncated: Boolean get() = truncatedFlag

        override val body: Flow<ByteArray> = flow {
            try {
                if (first.isNotEmpty()) emit(first)
                while (true) {
                    val reply = JvmWebClient.pullFetch(streamId)
                    if (reply.error) {
                        throw ApiException(reply.meta.status.takeIf { it > 0 } ?: 502, reply.meta.message)
                    }
                    if (reply.truncated) truncatedFlag = true
                    if (reply.body.isNotEmpty()) emit(reply.body)
                    if (reply.eof) break
                }
            } finally {
                close()
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            uploads.cancel()
            JvmWebClient.closeFetch(streamId)
        }
    }

    /** 出站 WebSocket：下行用长轮询，上行直接投 Host。 */
    private class WsConnection(private val streamId: String) : WebSocketConnection {

        private val channel = Channel<WsEvent>(Channel.BUFFERED)

        @Volatile
        private var closed = false

        private val job = JvmWorker.scope.launch {
            try {
                while (!closed) {
                    val reply = pullWs()
                    if (reply.error) throw ApiException(502, reply.message)
                    if (reply.eof) break
                    if (reply.pending) continue
                    reply.frames.forEach { frame -> channel.send(decodeFrame(frame)) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                channel.close(e)
                return@launch
            }
            channel.close()
        }

        override val id: String? = null

        override val flow: Flow<WsEvent> = channel.receiveAsFlow()

        private suspend fun pullWs(): HttpWsPullReply {
            val reply = callHostAsync(
                HostSubjects.HTTP_WS_PULL,
                ServiceWire.encode(HttpWsPullRequest.serializer(), HttpWsPullRequest(streamId)),
                PULL_TIMEOUT,
            )
            return HttpWsPullWire.decode(reply)
        }

        override fun send(event: String, data: JsonElement?) {
            if (closed) return
            val text = buildJsonObject {
                put("event", event)
                put("data", data ?: JsonNull)
            }.toString()
            runCatching {
                JvmHostLink.post(
                    HostSubjects.HTTP_WS_SEND,
                    HttpWsSendWire.encode(
                        HttpWsSendRequest(streamId, HttpWsFrame(text = true, data = text.encodeToByteArray())),
                    ),
                )
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching {
                JvmHostLink.post(
                    HostSubjects.HTTP_WS_CLOSE,
                    ServiceWire.encode(HttpWsCloseRequest.serializer(), HttpWsCloseRequest(streamId)),
                )
            }
            job.cancel()
            channel.close()
        }

        override suspend fun await() = job.join()

        private fun decodeFrame(frame: HttpWsFrame): WsEvent {
            val text = frame.data.decodeToString()
            if (!frame.text) return WsEvent("message", JsonPrimitive(text))
            val element = runCatching { JvmWebClient.json.parseToJsonElement(text) }.getOrNull()
                ?: return WsEvent("message", JsonPrimitive(text))
            val obj = element as? JsonObject ?: return WsEvent("message", element)
            val event = (obj["event"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifEmpty { "message" }
            return WsEvent(event, obj["data"])
        }
    }
}
