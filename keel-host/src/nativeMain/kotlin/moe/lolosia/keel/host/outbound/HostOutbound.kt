package moe.lolosia.keel.host.outbound

import io.ktor.client.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.websocket.*
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.cinterop.CPointer
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.lolosia.keel.abi.c.*
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.error.KeelErrorEntry
import moe.lolosia.keel.api.error.KeelErrorPayload
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.http.*
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.wire.BinaryFrame
import moe.lolosia.keel.host.HostMetrics
import moe.lolosia.keel.host.middleware.MiddlewarePhase
import moe.lolosia.keel.host.middleware.MiddlewarePipeline
import moe.lolosia.keel.host.middleware.MiddlewareRequest
import moe.lolosia.keel.host.plugin.HostPump

/**
 * Host 的出站 HTTP / WebSocket 中枢。
 *
 * - 插件只负责编解码与拉取，网络连接、并发限制、统计与中间件都在这里；
 * - 每次拉取是一个短协程：有数据立即回包，没数据最多等 [PULL_WAIT_MS] 后回 `pending`，
 *   泵线程不参与任何网络等待；
 * - 响应体按块入队，队列满时生产协程挂起，形成端到端背压。
 */
internal object HostOutbound {

    /** 单插件出站并发上限；超出排队而不是拒绝。 */
    private const val MAX_CONCURRENCY = 8

    /** 一次拉取的最长等待；超时回 `pending`，插件侧再拉一次。 */
    private const val PULL_WAIT_MS = 15_000L

    private const val MIN_TIMEOUT_MS = 1_000L
    private const val MAX_TIMEOUT_MS = 300_000L
    private const val MAX_BYTES_LIMIT = 512L * 1024 * 1024
    private const val READ_BUFFER = 8192

    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建出站锁失败")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val client: HttpClient by lazy { createOutboundClient(followRedirects = true) }
    private val clientNoRedirect: HttpClient by lazy { createOutboundClient(followRedirects = false) }

    private val sessions = mutableMapOf<String, FetchSession>()

    /** `pluginId:uploadId` → 上行通道；由写出协程消费。 */
    private val uploads = mutableMapOf<String, UploadChannel>()

    private val wsSessions = mutableMapOf<String, WsSession>()
    private val permits = mutableMapOf<ULong, Semaphore>()
    private var nextId = 0L

    // ——— 打开 / 拉取 / 关闭 ———

    /** 登记一次出站请求并立即返回 streamId；连接在后台建立。 */
    fun openFetch(pluginId: ULong, request: HttpFetchRequest): String {
        requireFetchUrl(request.url)
        require(request.method.isNotBlank()) { "HTTP 方法不能为空" }
        val id = newId("f")
        val session = FetchSession(pluginId, id, request)
        withLock {
            sessions[id] = session
            // 上行会话必须在回执给插件之前登记：插件拿到 streamId 就会开始推内容
            session.uploads.forEach { (uploadId, upload) -> uploads[uploadKey(pluginId, uploadId)] = upload }
        }
        session.job = scope.launch { runFetch(session) }
        return id
    }

    /**
     * 接收插件推来的一块上行内容。
     *
     * 回执不在这里发：泵线程只把块交给写出协程，由它把数据真正写进连接之后再回 COMPLETE，
     * 插件因此永远最多比连接超前一块。
     */
    fun pushUpload(pluginId: ULong, subject: ULong, correlation: ULong, payload: ByteArray?) {
        val frame = BinaryFrame.decode(payload ?: ByteArray(0))
        val meta = runCatching {
            ServiceWire.decode(HttpUploadPushMeta.serializer(), frame.meta)
        }.getOrNull()
        if (meta == null) {
            replyError(pluginId, subject, correlation, "上行内容无法解码")
            return
        }
        val upload = withLock { uploads[uploadKey(pluginId, meta.uploadId)] }
        if (upload == null) {
            replyError(pluginId, subject, correlation, "上行会话不存在：${meta.uploadId}")
            return
        }
        upload.offer(
            PendingChunk(
                correlation = correlation,
                bytes = frame.body,
                eof = frame.eof,
                error = meta.error,
            ),
        )
    }
    /** 拉取下一块；长轮询，泵线程不阻塞。 */
    fun pullFetch(pluginId: ULong, subject: ULong, correlation: ULong, streamId: String) {
        val session = withLock { sessions[streamId] }
        if (session == null || session.pluginId != pluginId) {
            replyFetch(
                pluginId, subject, correlation,
                pullFrame(status = 404, error = true, eof = true, message = "出站会话不存在：$streamId"),
            )
            return
        }
        scope.launch {
            val result = withTimeoutOrNull(PULL_WAIT_MS) { session.channel.receiveCatching() }
            val reply = when {
                result == null -> pullFrame(pending = true)
                result.isClosed -> pullFrame(eof = true)
                else -> result.getOrNull() ?: pullFrame(eof = true)
            }
            replyFetch(pluginId, subject, correlation, reply)
        }
    }

    /** 拉取请求本身非法：回一条错误帧。 */
    fun failFetch(pluginId: ULong, subject: ULong, correlation: ULong, message: String) {
        replyFetch(
            pluginId,
            subject,
            correlation,
            pullFrame(error = true, eof = true, status = 400, message = message),
        )
    }

    /** 取消并释放一个出站请求。 */
    fun closeFetch(pluginId: ULong, streamId: String) {
        val session = withLock { sessions[streamId] } ?: return
        if (session.pluginId != pluginId) return
        withLock {
            sessions.remove(streamId)
            session.uploads.forEach { (uploadId, _) -> uploads.remove(uploadKey(pluginId, uploadId)) }
        }
        session.job?.cancel()
        session.failUploads("出站请求已取消")
        session.finish()
    }

    // ——— WebSocket ———

    /** 登记一条出站 WebSocket 并立即返回 streamId。 */
    fun openWs(pluginId: ULong, request: HttpWsOpenRequest): String {
        requireWsUrl(request.url)
        val id = newId("w")
        val session = WsSession(pluginId, id, request)
        withLock { wsSessions[id] = session }
        session.job = scope.launch { runWs(session) }
        return id
    }

    /** 拉取下行帧；与 HTTP 共用长轮询语义。 */
    fun pullWs(pluginId: ULong, subject: ULong, correlation: ULong, streamId: String) {
        val session = withLock { wsSessions[streamId] }
        if (session == null || session.pluginId != pluginId) {
            replyWs(
                pluginId, subject, correlation,
                HttpWsPullReply(eof = true, error = true, message = "出站 WebSocket 不存在：$streamId"),
            )
            return
        }
        scope.launch {
            val result = withTimeoutOrNull(PULL_WAIT_MS) { session.channel.receiveCatching() }
            val reply = when {
                result == null -> HttpWsPullReply(pending = true)
                result.isClosed -> HttpWsPullReply(eof = true)
                else -> result.getOrNull() ?: HttpWsPullReply(eof = true)
            }
            replyWs(pluginId, subject, correlation, reply)
        }
    }

    /** 发送一个上行帧；连接尚未建立时先入队。 */
    fun sendWs(pluginId: ULong, request: HttpWsSendRequest) {
        val session = withLock { wsSessions[request.streamId] } ?: return
        if (session.pluginId != pluginId) return
        if (session.outbound.trySend(request.frame).isFailure) {
            Log.warn("出站 WebSocket 上行队列已满，丢弃一帧（${request.streamId}）", tag = "Outbound")
        }
    }

    /** 关闭一条出站 WebSocket。 */
    fun closeWs(pluginId: ULong, request: HttpWsCloseRequest) {
        val session = withLock { wsSessions[request.streamId] } ?: return
        if (session.pluginId != pluginId) return
        withLock { wsSessions.remove(request.streamId) }
        session.job?.cancel()
        session.finish()
    }

    /** 插件停用 / 卸载：取消它名下全部出站会话。 */
    fun cancelPlugin(pluginId: ULong) {
        withLock { permits.remove(pluginId) }
        val fetches = withLock {
            sessions.values.filter { it.pluginId == pluginId }.onEach { session ->
                sessions.remove(session.id)
                session.uploads.forEach { (uploadId, _) -> uploads.remove(uploadKey(pluginId, uploadId)) }
            }
        }
        fetches.forEach {
            it.job?.cancel()
            it.failUploads("插件已停用")
            it.finish()
        }
        val sockets = withLock {
            wsSessions.values.filter { it.pluginId == pluginId }.onEach { wsSessions.remove(it.id) }
        }
        sockets.forEach {
            it.job?.cancel()
            it.finish()
        }
    }

    /** 进程退出：取消全部会话并释放客户端。 */
    fun shutdown() {
        val fetches = withLock {
            sessions.values.toList().also {
                sessions.clear()
                uploads.clear()
            }
        }
        fetches.forEach {
            it.job?.cancel()
            it.failUploads("Host 正在退出")
            it.finish()
        }
        val sockets = withLock {
            wsSessions.values.toList().also { wsSessions.clear() }
        }
        sockets.forEach {
            it.job?.cancel()
            it.finish()
        }
        runCatching { client.close() }
        runCatching { clientNoRedirect.close() }
    }

    // ——— HTTP 实现 ———

    private suspend fun runFetch(session: FetchSession) {
        val request = session.request
        val host = hostOf(request.url)
        HostMetrics.beginOutbound()
        val started = TimeSource.Monotonic.markNow()
        var status = 0
        var blocked = false
        var error = false
        try {
            when (val decision = middleware(session)) {
                is MiddlewarePipeline.OutboundOutcome.Reject -> {
                    blocked = true
                    status = decision.status
                    session.failUploads("出站请求被中间件拒绝")
                    session.offer(
                        pullFrame(
                            status = status,
                            error = true,
                            eof = true,
                            message = decision.message,
                        ),
                    )
                    return
                }

                is MiddlewarePipeline.OutboundOutcome.Respond -> {
                    status = decision.status
                    session.failUploads("出站请求被中间件短路")
                    session.offer(
                        pullFrame(
                            head = true,
                            status = status,
                            headers = decision.headers,
                        ),
                    )
                    if (decision.body.isNotEmpty()) {
                        session.offer(pullFrame(body = decision.body))
                    }
                    session.offer(pullFrame(eof = true))
                    return
                }

                is MiddlewarePipeline.OutboundOutcome.Continue -> {
                    val merged = LinkedHashMap(request.headers)
                    merged.putAll(decision.headers)
                    status = permitOf(session.pluginId).withPermit { execute(session, merged) }
                    if (status == 0) error = true
                }
            }
        } catch (e: TimeoutCancellationException) {
            error = true
            status = 504
            session.offer(pullFrame(status = 504, error = true, eof = true, message = "出站请求超时"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error = true
            status = 502
            session.offer(
                pullFrame(
                    status = 502,
                    error = true,
                    eof = true,
                    message = e.message ?: "出站请求失败",
                ),
            )
        } finally {
            withContext(NonCancellable) {
                HostMetrics.finishOutbound(
                    host = host,
                    status = status,
                    elapsedMicros = started.elapsedNow().inWholeMicroseconds,
                    blocked = blocked,
                    error = error,
                )
            }
            // 连接已结束：还在等回执的上行块要立刻失败，不能让它挂到插件的超时
            session.failUploads("出站请求已结束")
            withLock {
                session.uploads.forEach { (uploadId, _) ->
                    uploads.remove(uploadKey(session.pluginId, uploadId))
                }
            }
            session.finish()
        }
    }

    /** 真正发请求并逐块回投；返回状态码。 */
    private suspend fun execute(session: FetchSession, merged: Map<String, String>): Int {
        val request = session.request
        val timeout = request.timeoutMillis.takeIf { it > 0 }
            ?.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val maxBytes = if (request.maxBytes <= 0) Long.MAX_VALUE
        else request.maxBytes.coerceIn(1L, MAX_BYTES_LIMIT)

        var status = 0
        var total = 0L

        suspend fun perform() {
            val http = if (request.followRedirects) client else clientNoRedirect
            val response = http.request(request.url) {
                method = HttpMethod.parse(request.method.uppercase())
                merged.forEach { (name, value) ->
                    if (!isForbiddenHeader(name)) header(name, value)
                }
                // 请求体按段流式写出：字面量直接写，流式段边拉边写，
                // 整包不会进内存，也不会在 Host 侧形成无界缓冲。
                if (request.bodySegments.isNotEmpty()) {
                    val body = StreamBody(session, merged, request.contentType)
                    // 引擎不保证读 OutgoingContent.contentType，这里显式补上
                    if (!merged.keys.any { it.equals("Content-Type", true) }) {
                        header(HttpHeaders.ContentType, body.contentType.toString())
                    }
                    setBody(body)
                }
            }
            status = response.status.value
            val responseHeaders = response.headers.entries()
                .associate { it.key to it.value.joinToString(",") }
            session.offer(pullFrame(head = true, status = status, headers = responseHeaders))

            val channel = response.bodyAsChannel()
            val buffer = ByteArray(READ_BUFFER)
            var truncated = false
            try {
                while (true) {
                    val read = channel.readAvailable(buffer, 0, buffer.size)
                    if (read <= 0) break
                    if (maxBytes != Long.MAX_VALUE && total + read > maxBytes) {
                        val allowed = (maxBytes - total).toInt().coerceAtLeast(0)
                        if (allowed > 0) {
                            total += allowed
                            session.offer(pullFrame(body = buffer.copyOf(allowed)))
                        }
                        truncated = true
                        break
                    }
                    total += read
                    session.offer(pullFrame(body = buffer.copyOf(read)))
                }
            } finally {
                if (truncated) runCatching { channel.cancel(CancellationException("响应体超过 maxBytes")) }
            }
            session.offer(pullFrame(eof = true, truncated = truncated))
        }

        if (timeout == null) perform() else withTimeout(timeout) { perform() }
        return status
    }

    private suspend fun middleware(session: FetchSession): MiddlewarePipeline.OutboundOutcome {
        val url = session.request.url
        return MiddlewarePipeline.outbound(
            MiddlewareRequest(
                phase = MiddlewarePhase.OUTBOUND,
                method = session.request.method,
                path = pathOf(url),
                query = queryOf(url),
                headers = session.request.headers,
                host = hostOf(url),
                traceId = session.id,
                pluginId = session.pluginId,
                url = url,
            ),
        )
    }

    // ——— WebSocket 实现 ———

    private suspend fun runWs(session: WsSession) {
        val host = hostOf(session.request.url)
        HostMetrics.beginOutbound()
        val started = TimeSource.Monotonic.markNow()
        var status = 0
        var blocked = false
        var error = false
        try {
            when (val decision = middlewareWs(session)) {
                is MiddlewarePipeline.OutboundOutcome.Reject -> {
                    blocked = true
                    status = decision.status
                    session.offer(HttpWsPullReply(eof = true, error = true, message = decision.message))
                    return
                }

                is MiddlewarePipeline.OutboundOutcome.Respond -> {
                    status = decision.status
                    session.offer(HttpWsPullReply(eof = true))
                    return
                }

                is MiddlewarePipeline.OutboundOutcome.Continue -> {
                    val merged = LinkedHashMap(session.request.headers)
                    merged.putAll(decision.headers)
                    val timeout = session.request.timeoutMillis.takeIf { it > 0 }
                        ?.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
                    val ws = if (timeout == null) {
                        connect(session, merged)
                    } else {
                        withTimeout(timeout) { connect(session, merged) }
                    }
                    session.socket = ws
                    status = 101
                    pumpWs(session, ws)
                }
            }
        } catch (e: TimeoutCancellationException) {
            error = true
            status = 504
            session.offer(HttpWsPullReply(eof = true, error = true, message = "出站 WebSocket 超时"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error = true
            status = 502
            session.offer(
                HttpWsPullReply(eof = true, error = true, message = e.message ?: "出站 WebSocket 失败"),
            )
        } finally {
            runCatching { session.socket?.close() }
            withContext(NonCancellable) {
                HostMetrics.finishOutbound(
                    host = host,
                    status = status,
                    elapsedMicros = started.elapsedNow().inWholeMicroseconds,
                    blocked = blocked,
                    error = error,
                )
            }
            session.finish()
        }
    }

    private suspend fun connect(session: WsSession, merged: Map<String, String>): DefaultClientWebSocketSession =
        client.webSocketSession {
            url(session.request.url)
            merged.forEach { (name, value) ->
                if (!isForbiddenWsHeader(name)) header(name, value)
            }
        }

    private suspend fun pumpWs(session: WsSession, ws: DefaultClientWebSocketSession) {
        val sender = scope.launch {
            for (frame in session.outbound) {
                val outgoing = if (frame.text) Frame.Text(frame.data.decodeToString())
                else Frame.Binary(true, frame.data)
                runCatching { ws.send(outgoing) }
                    .onFailure { Log.warn("出站 WebSocket 发送失败：${it.message}", tag = "Outbound") }
            }
        }
        try {
            for (frame in ws.incoming) {
                when (frame) {
                    is Frame.Text -> session.offer(
                        HttpWsPullReply(frames = listOf(HttpWsFrame(text = true, data = frame.data))),
                    )

                    is Frame.Binary -> session.offer(
                        HttpWsPullReply(frames = listOf(HttpWsFrame(text = false, data = frame.data))),
                    )

                    is Frame.Close -> break
                    else -> Unit
                }
            }
        } finally {
            sender.cancel()
        }
        session.offer(HttpWsPullReply(eof = true))
    }

    private suspend fun middlewareWs(session: WsSession): MiddlewarePipeline.OutboundOutcome {
        val url = session.request.url
        return MiddlewarePipeline.outbound(
            MiddlewareRequest(
                phase = MiddlewarePhase.OUTBOUND,
                method = "GET",
                path = pathOf(url),
                query = queryOf(url),
                headers = session.request.headers,
                host = hostOf(url),
                traceId = session.id,
                pluginId = session.pluginId,
                url = url,
            ),
        )
    }

    // ——— 会话 ———

    private class FetchSession(
        val pluginId: ULong,
        val id: String,
        val request: HttpFetchRequest,
    ) {
        val channel = Channel<PullFrame>(1)

        /** 本次请求里的流式段；uploadId → 通道。 */
        val uploads: Map<String, UploadChannel> = request.bodySegments
            .filter { it.uploadId.isNotEmpty() }
            .associate {
                it.uploadId to UploadChannel(
                    id = it.uploadId,
                    size = it.size,
                    pluginId = pluginId,
                    subject = HostSubjects.HTTP_UPLOAD_PUSH.toULong(),
                )
            }

        var job: Job? = null

        /** 请求体总长度；有一个流式段长度未知就返回 null（改走 chunked）。 */
        fun contentLength(): Long? {
            var total = 0L
            request.bodySegments.forEach { segment ->
                if (segment.uploadId.isEmpty()) {
                    total += segment.bytes.size.toLong()
                } else {
                    val size = uploads[segment.uploadId]?.size ?: -1
                    if (size < 0) return null
                    total += size
                }
            }
            return total
        }

        suspend fun offer(reply: PullFrame) {
            try {
                channel.send(reply)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // 会话已关闭：丢弃即可，插件侧会按 eof / 超时结束
            }
        }

        /** 让所有在等回执的上行块立刻失败，避免插件白等到自己的超时。 */
        fun failUploads(message: String) {
            uploads.values.forEach { it.fail(message) }
        }

        fun finish() {
            channel.close()
        }
    }

    /**
     * 一条上行通道。
     *
     * 容量 1：插件每推一块都要等 Host 写进连接后的回执，
     * 所以这里最多只会积压一块；容量再大也只是把内存搬到 Host。
     */
    private class UploadChannel(
        val id: String,
        val size: Long,
        val pluginId: ULong,
        val subject: ULong,
    ) {

        private val queue = Channel<PendingChunk>(1)

        @Volatile
        private var closed = false

        /** 收下一块；连接已结束 / 被取消时返回 null。 */
        suspend fun take(): PendingChunk? = queue.receiveCatching().getOrNull()

        fun offer(chunk: PendingChunk) {
            if (closed) {
                HostOutbound.replyError(pluginId, subject, chunk.correlation, "上行会话已关闭")
                return
            }
            if (queue.trySend(chunk).isFailure) {
                HostOutbound.replyError(pluginId, subject, chunk.correlation, "上行内容重叠：上一块尚未写完")
            }
        }

        /** 关闭通道，并给排队中的块回一条错误，避免插件一直等。 */
        fun fail(message: String) {
            if (closed) return
            closed = true
            while (true) {
                val chunk = queue.tryReceive().getOrNull() ?: break
                HostOutbound.replyError(pluginId, subject, chunk.correlation, message)
            }
            queue.close()
        }
    }

    /** 插件推来的一块上行内容；[correlation] 用来在写完后回执。 */
    private class PendingChunk(
        val correlation: ULong,
        val bytes: ByteArray,
        val eof: Boolean,
        val error: String,
    )

    /** `pluginId:uploadId`；uploadId 由插件生成，必须带插件命名空间。 */
    private fun uploadKey(pluginId: ULong, uploadId: String): String = "$pluginId:$uploadId"

    /** 请求体写出器：字面量段直接写，流式段边拉边写。 */
    private class StreamBody(
        private val session: FetchSession,
        private val requestHeaders: Map<String, String>,
        private val fallbackContentType: String?,
    ) : OutgoingContent.WriteChannelContent() {

        override val contentType: ContentType =
            requestHeaders.entries.firstOrNull { it.key.equals("Content-Type", true) }
                ?.value
                ?.let { runCatching { ContentType.parse(it) }.getOrNull() }
                ?: fallbackContentType?.let { runCatching { ContentType.parse(it) }.getOrNull() }
                ?: ContentType.Application.OctetStream

        override val contentLength: Long? = session.contentLength()

        override suspend fun writeTo(channel: ByteWriteChannel) {
            for (segment in session.request.bodySegments) {
                if (segment.bytes.isNotEmpty()) channel.writeFully(segment.bytes)
                if (segment.uploadId.isEmpty()) continue

                val upload = session.uploads[segment.uploadId] ?: continue
                while (true) {
                    val chunk = upload.take()
                        ?: throw IllegalStateException("请求体上行中断：${segment.uploadId}")
                    if (chunk.error.isNotEmpty()) {
                        replyError(upload.pluginId, upload.subject, chunk.correlation, chunk.error)
                        throw IllegalStateException("请求体上行失败：${chunk.error}")
                    }
                    if (chunk.bytes.isNotEmpty()) channel.writeFully(chunk.bytes)
                    // 写完才回执：插件的下一块不会早于这里
                    replyOk(upload.pluginId, upload.subject, chunk.correlation)
                    if (chunk.eof) break
                }
            }
        }
    }

    private class WsSession(
        val pluginId: ULong,
        val id: String,
        val request: HttpWsOpenRequest,
    ) {
        val channel = Channel<HttpWsPullReply>(1)
        val outbound = Channel<HttpWsFrame>(32)
        var job: Job? = null

        @Volatile
        var socket: DefaultClientWebSocketSession? = null

        suspend fun offer(reply: HttpWsPullReply) {
            try {
                channel.send(reply)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // 会话已关闭
            }
        }

        fun finish() {
            channel.close()
            outbound.close()
        }
    }

    // ——— 工具 ———

    private fun newId(prefix: String): String = withLock { "$prefix${++nextId}" }

    private fun permitOf(pluginId: ULong): Semaphore = withLock {
        permits.getOrPut(pluginId) { Semaphore(MAX_CONCURRENCY) }
    }

    private fun requireFetchUrl(url: String) {
        require(url.startsWith("http://") || url.startsWith("https://")) {
            "出站 HTTP 只支持 http / https：$url"
        }
    }

    private fun requireWsUrl(url: String) {
        require(url.startsWith("ws://") || url.startsWith("wss://")) {
            "出站 WebSocket 只支持 ws / wss：$url"
        }
    }

    private fun isForbiddenHeader(name: String): Boolean = when (name.lowercase()) {
        "host", "content-length", "connection", "transfer-encoding", "upgrade" -> true
        else -> false
    }

    private fun isForbiddenWsHeader(name: String): Boolean =
        isForbiddenHeader(name) || name.lowercase().startsWith("sec-websocket-")

    private fun hostOf(url: String): String =
        url.substringAfter("://", url).substringBefore('/').substringBefore('?')

    private fun pathOf(url: String): String {
        val rest = url.substringAfter("://", url)
        val path = if (rest.contains('/')) rest.substringAfter('/') else ""
        return "/" + path.substringBefore('?')
    }

    private fun queryOf(url: String): Map<String, List<String>> {
        val query = url.substringAfter('?', "").substringBefore('#')
        if (query.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, MutableList<String>>()
        query.split('&').filter { it.isNotEmpty() }.forEach { pair ->
            val name = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            out.getOrPut(name) { mutableListOf() } += value
        }
        return out
    }

    private fun replyFetch(pluginId: ULong, subject: ULong, correlation: ULong, frame: PullFrame) {
        if (correlation == 0uL) return
        HostPump.replyTo(
            pluginId = pluginId,
            subject = subject,
            correlation = correlation,
            payload = BinaryFrame.encode(frame.flags, frame.meta, frame.body),
        )
    }

    /** 组装一次拉取结果；字节段走原始字节，控制字段才进 CBOR。 */
    private fun pullFrame(
        body: ByteArray = ByteArray(0),
        head: Boolean = false,
        eof: Boolean = false,
        pending: Boolean = false,
        truncated: Boolean = false,
        error: Boolean = false,
        status: Int = 0,
        headers: Map<String, String> = emptyMap(),
        message: String = "",
    ): PullFrame {
        var flags = 0
        if (head) flags = flags or BinaryFrame.FLAG_HEAD
        if (eof) flags = flags or BinaryFrame.FLAG_EOF
        if (pending) flags = flags or BinaryFrame.FLAG_PENDING
        if (truncated) flags = flags or BinaryFrame.FLAG_TRUNCATED
        if (error) flags = flags or BinaryFrame.FLAG_ERROR
        val meta = if (head || error) {
            ServiceWire.encode(
                HttpFetchPullMeta.serializer(),
                HttpFetchPullMeta(status = status, headers = headers, message = message),
            )
        } else {
            ByteArray(0)
        }
        return PullFrame(flags, meta, body)
    }

    /** 一次拉取结果；[meta] 只在 `head` / `error` 帧里非空。 */
    private class PullFrame(
        val flags: Int,
        val meta: ByteArray = ByteArray(0),
        val body: ByteArray = ByteArray(0),
    )

    private fun replyWs(pluginId: ULong, subject: ULong, correlation: ULong, reply: HttpWsPullReply) {
        if (correlation == 0uL) return
        HostPump.replyTo(
            pluginId = pluginId,
            subject = subject,
            correlation = correlation,
            payload = ServiceWire.encode(HttpWsPullReply.serializer(), reply),
        )
    }

    /** 上行一块已写进连接，回执放行插件的下一块。 */
    private fun replyOk(pluginId: ULong, subject: ULong, correlation: ULong) {
        if (correlation == 0uL) return
        HostPump.replyTo(pluginId, subject, correlation, ByteArray(0))
    }

    /** 上行失败：回错误信封，插件侧重建为远端异常。 */
    private fun replyError(pluginId: ULong, subject: ULong, correlation: ULong, message: String) {
        if (correlation == 0uL) return
        val payload = Json.encodeToString(
            KeelErrorPayload(
                plugin = "host",
                chain = listOf(KeelErrorEntry(type = "OutboundError", message = message)),
            ),
        ).encodeToByteArray()
        HostPump.replyTo(pluginId, subject, correlation, payload, KEEL_ERR_FAILED.toInt())
    }

    private inline fun <T> withLock(block: () -> T): T {
        keel_lock_acquire(lock)
        try {
            return block()
        } finally {
            keel_lock_release(lock)
        }
    }
}
