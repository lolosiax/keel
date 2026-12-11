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
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.http.*
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.wire.BinaryFrame
import moe.lolosia.keel.host.jvm.JvmMetrics
import moe.lolosia.keel.host.middleware.MiddlewarePhase
import moe.lolosia.keel.host.middleware.MiddlewarePipeline
import moe.lolosia.keel.host.middleware.MiddlewareRequest

/**
 * JVM 调试 Host 的出站 HTTP / WebSocket 中枢。
 *
 * 与 Native 的 `HostOutbound` 语义一致：插件只做编解码与拉取，连接、并发限制与
 * 会话生命周期都在 Host；差异是 JVM 的 `KeelHostBridge.request` 本身是阻塞调用，
 * 所以拉取直接阻塞等待（最多 [PULL_WAIT_MS]）后返回，不需要 correlation 回投。
 */
internal object JvmHostOutbound {

    /** 单插件出站并发上限；超出排队而不是拒绝。 */
    private const val MAX_CONCURRENCY = 8

    /** 一次拉取的最长等待；超时回 `pending`，插件侧再拉一次。 */
    private const val PULL_WAIT_MS = 15_000L

    /** 上行块写入连接后的回执上限。 */
    private val UPLOAD_ACK_TIMEOUT = 5.minutes

    private const val MIN_TIMEOUT_MS = 1_000L
    private const val MAX_TIMEOUT_MS = 300_000L
    private const val MAX_BYTES_LIMIT = 512L * 1024 * 1024
    private const val READ_BUFFER = 8192

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client: HttpClient by lazy { createOutboundClient(followRedirects = true) }
    private val clientNoRedirect: HttpClient by lazy { createOutboundClient(followRedirects = false) }

    private val sessions = ConcurrentHashMap<String, FetchSession>()

    /** `pluginId:uploadId` → 上行通道；由写出协程消费。 */
    private val uploads = ConcurrentHashMap<String, UploadChannel>()

    private val wsSessions = ConcurrentHashMap<String, WsSession>()
    private val permits = ConcurrentHashMap<Long, Semaphore>()
    private val sequence = AtomicLong()

    // ——— 打开 / 拉取 / 关闭 ———

    /** 登记一次出站请求并立即返回 streamId；连接在后台建立。 */
    fun openFetch(pluginId: Long, request: HttpFetchRequest): String {
        requireFetchUrl(request.url)
        require(request.method.isNotBlank()) { "HTTP 方法不能为空" }
        val id = newId("f")
        val session = FetchSession(pluginId, id, request)
        sessions[id] = session
        // 上行会话必须在回执给插件之前登记：插件拿到 streamId 就会开始推内容
        session.uploads.forEach { (uploadId, upload) -> uploads[uploadKey(pluginId, uploadId)] = upload }
        session.job = scope.launch { runFetch(session) }
        return id
    }

    /**
     * 接收插件推来的一块上行内容。
     *
     * 阻塞到写出协程把这一块真正写进连接之后再返回；插件因此最多比连接超前一块。
     */
    fun pushUpload(pluginId: Long, payload: ByteArray): ByteArray {
        val frame = BinaryFrame.decode(payload)
        val meta = ServiceWire.decode(HttpUploadPushMeta.serializer(), frame.meta)
        val upload = uploads[uploadKey(pluginId, meta.uploadId)]
            ?: throw IllegalStateException("上行会话不存在：${meta.uploadId}")
        val ack = CompletableDeferred<Unit>()
        val chunk = PendingChunk(bytes = frame.body, eof = frame.eof, error = meta.error, ack = ack)
        if (upload.queue.trySend(chunk).isFailure) {
            throw IllegalStateException("上行内容重叠：上一块尚未写完")
        }
        return try {
            runBlocking { withTimeout(UPLOAD_ACK_TIMEOUT) { ack.await() } }
            ByteArray(0)
        } catch (e: TimeoutCancellationException) {
            throw IllegalStateException("上行写入超时：${meta.uploadId}")
        }
    }

    /** 拉取下一块；无数据时最多等 [PULL_WAIT_MS] 后返回 `pending` 帧。 */
    fun pullFetch(pluginId: Long, streamId: String): ByteArray {
        val session = sessions[streamId]
        if (session == null || session.pluginId != pluginId) {
            return pullFrame(status = 404, error = true, eof = true, message = "出站会话不存在：$streamId").encode()
        }
        val result = runBlocking { withTimeoutOrNull(PULL_WAIT_MS) { session.channel.receiveCatching() } }
        val frame = when {
            result == null -> pullFrame(pending = true)
            result.isClosed -> pullFrame(eof = true)
            else -> result.getOrNull() ?: pullFrame(eof = true)
        }
        return frame.encode()
    }

    /** 取消并释放一个出站请求。 */
    fun closeFetch(pluginId: Long, streamId: String) {
        val session = sessions[streamId] ?: return
        if (session.pluginId != pluginId) return
        sessions.remove(streamId)
        session.uploads.forEach { (uploadId, _) -> uploads.remove(uploadKey(pluginId, uploadId)) }
        session.job?.cancel()
        session.failUploads("出站请求已取消")
        session.finish()
    }

    // ——— WebSocket ———

    /** 登记一条出站 WebSocket 并立即返回 streamId。 */
    fun openWs(pluginId: Long, request: HttpWsOpenRequest): String {
        requireWsUrl(request.url)
        val id = newId("w")
        val session = WsSession(pluginId, id, request)
        wsSessions[id] = session
        session.job = scope.launch { runWs(session) }
        return id
    }

    /** 拉取下行帧；与 HTTP 共用长轮询语义。 */
    fun pullWs(pluginId: Long, streamId: String): ByteArray {
        val session = wsSessions[streamId]
        if (session == null || session.pluginId != pluginId) {
            return HttpWsPullWire.encode(
                HttpWsPullReply(eof = true, error = true, message = "出站 WebSocket 不存在：$streamId"),
            )
        }
        val result = runBlocking { withTimeoutOrNull(PULL_WAIT_MS) { session.channel.receiveCatching() } }
        val reply = when {
            result == null -> HttpWsPullReply(pending = true)
            result.isClosed -> HttpWsPullReply(eof = true)
            else -> result.getOrNull() ?: HttpWsPullReply(eof = true)
        }
        return HttpWsPullWire.encode(reply)
    }

    /** 发送一个上行帧；连接尚未建立时先入队。 */
    fun sendWs(pluginId: Long, request: HttpWsSendRequest) {
        val session = wsSessions[request.streamId] ?: return
        if (session.pluginId != pluginId) return
        if (session.outbound.trySend(request.frame).isFailure) {
            Log.warn("出站 WebSocket 上行队列已满，丢弃一帧（${request.streamId}）", tag = "Outbound")
        }
    }

    /** 关闭一条出站 WebSocket。 */
    fun closeWs(pluginId: Long, request: HttpWsCloseRequest) {
        val session = wsSessions[request.streamId] ?: return
        if (session.pluginId != pluginId) return
        wsSessions.remove(request.streamId)
        session.job?.cancel()
        session.finish()
    }

    /** 插件停用 / 卸载：取消它名下全部出站会话。 */
    fun cancelPlugin(pluginId: Long) {
        permits.remove(pluginId)
        sessions.values.filter { it.pluginId == pluginId }.forEach { session ->
            sessions.remove(session.id)
            session.uploads.forEach { (uploadId, _) -> uploads.remove(uploadKey(pluginId, uploadId)) }
            session.job?.cancel()
            session.failUploads("插件已停用")
            session.finish()
        }
        wsSessions.values.filter { it.pluginId == pluginId }.forEach { session ->
            wsSessions.remove(session.id)
            session.job?.cancel()
            session.finish()
        }
    }

    /** 进程退出：取消全部会话并释放客户端。 */
    fun shutdown() {
        sessions.values.toList().forEach { session ->
            sessions.remove(session.id)
            session.job?.cancel()
            session.failUploads("Host 正在退出")
            session.finish()
        }
        uploads.clear()
        wsSessions.values.toList().forEach { session ->
            wsSessions.remove(session.id)
            session.job?.cancel()
            session.finish()
        }
        runCatching { client.close() }
        runCatching { clientNoRedirect.close() }
    }

    // ——— HTTP 实现 ———

    private suspend fun runFetch(session: FetchSession) {
        val request = session.request
        val host = hostOf(request.url)
        JvmMetrics.beginOutbound()
        val started = System.nanoTime()
        var status = 0
        var error = false
        var blocked = false
        try {
            when (val decision = middleware(request.url, request.method, request.headers, session.pluginId, session.id)) {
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
                    session.offer(pullFrame(head = true, status = status, headers = decision.headers))
                    if (decision.body.isNotEmpty()) session.offer(pullFrame(body = decision.body))
                    session.offer(pullFrame(eof = true))
                    return
                }

                is MiddlewarePipeline.OutboundOutcome.Continue -> {
                    val merged = LinkedHashMap(request.headers)
                    merged.putAll(decision.headers)
                    val timeout = request.timeoutMillis.takeIf { it > 0 }
                        ?.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
                    status = if (timeout == null) {
                        permitOf(session.pluginId).withPermit { execute(session, merged) }
                    } else {
                        withTimeout(timeout) {
                            permitOf(session.pluginId).withPermit { execute(session, merged) }
                        }
                    }
                }
            }
            if (status == 0) {
                error = true
                session.offer(pullFrame(status = 502, error = true, eof = true, message = "出站请求失败"))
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
                pullFrame(status = 502, error = true, eof = true, message = e.message ?: "出站请求失败"),
            )
        } finally {
            JvmMetrics.finishOutbound(host, status, (System.nanoTime() - started) / 1_000, blocked = blocked, error = error)
            // 连接已结束：还在等回执的上行块要立刻失败，不能让它挂到插件的超时
            session.failUploads("出站请求已结束")
            session.uploads.forEach { (uploadId, _) ->
                uploads.remove(uploadKey(session.pluginId, uploadId))
            }
            session.finish()
        }
    }

    /** 真正发请求并逐块回投；返回状态码。 */
    private suspend fun execute(session: FetchSession, headers: Map<String, String>): Int {
        val request = session.request
        val maxBytes = if (request.maxBytes <= 0) Long.MAX_VALUE
        else request.maxBytes.coerceIn(1L, MAX_BYTES_LIMIT)

        var status = 0
        var total = 0L

        val http = if (request.followRedirects) client else clientNoRedirect
        val response = http.request(request.url) {
            method = HttpMethod.parse(request.method.uppercase())
            headers.forEach { (name, value) ->
                if (!isForbiddenHeader(name)) header(name, value)
            }
            // 请求体按段流式写出：字面量直接写，流式段边拉边写，
            // 整包不会进内存，也不会在 Host 侧形成无界缓冲。
            if (request.bodySegments.isNotEmpty()) {
                val body = StreamBody(session, headers, request.contentType)
                // 引擎不保证读 OutgoingContent.contentType，这里显式补上
                if (!headers.keys.any { it.equals("Content-Type", true) }) {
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
        return status
    }

    // ——— WebSocket 实现 ———

    private suspend fun runWs(session: WsSession) {
        val host = hostOf(session.request.url)
        JvmMetrics.beginOutbound()
        val started = System.nanoTime()
        var status = 0
        var error = false
        var blocked = false
        try {
            when (val decision = middleware(session.request.url, "GET", session.request.headers, session.pluginId, session.id)) {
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
            JvmMetrics.finishOutbound(host, status, (System.nanoTime() - started) / 1_000, blocked = blocked, error = error)
            runCatching { session.socket?.close() }
            session.finish()
        }
    }

    private suspend fun connect(
        session: WsSession,
        headers: Map<String, String> = session.request.headers,
    ): DefaultClientWebSocketSession =
        client.webSocketSession {
            url(session.request.url)
            headers.forEach { (name, value) ->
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

    // ——— 会话 ———

    private class FetchSession(
        val pluginId: Long,
        val id: String,
        val request: HttpFetchRequest,
    ) {
        val channel = Channel<PullFrame>(1)

        /** 本次请求里的流式段；uploadId → 通道。 */
        val uploads: Map<String, UploadChannel> = request.bodySegments
            .filter { it.uploadId.isNotEmpty() }
            .associate {
                it.uploadId to UploadChannel(id = it.uploadId, size = it.size)
            }

        @Volatile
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

        suspend fun offer(frame: PullFrame) {
            try {
                channel.send(frame)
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
    private class UploadChannel(val id: String, val size: Long) {

        val queue = Channel<PendingChunk>(1)

        @Volatile
        private var closed = false

        /** 收下一块；连接已结束 / 被取消时返回 null。 */
        suspend fun take(): PendingChunk? = queue.receiveCatching().getOrNull()

        /** 关闭通道，并给排队中的块回一条错误，避免插件一直等。 */
        fun fail(message: String) {
            if (closed) return
            closed = true
            while (true) {
                val chunk = queue.tryReceive().getOrNull() ?: break
                chunk.ack.completeExceptionally(IllegalStateException(message))
            }
            queue.close()
        }
    }

    /** 插件推来的一块上行内容；[ack] 在写进连接后完成。 */
    private class PendingChunk(
        val bytes: ByteArray,
        val eof: Boolean,
        val error: String,
        val ack: CompletableDeferred<Unit>,
    )

    /** `pluginId:uploadId`；uploadId 由插件生成，必须带插件命名空间。 */
    private fun uploadKey(pluginId: Long, uploadId: String): String = "$pluginId:$uploadId"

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
                        chunk.ack.completeExceptionally(IllegalStateException(chunk.error))
                        throw IllegalStateException("请求体上行失败：${chunk.error}")
                    }
                    if (chunk.bytes.isNotEmpty()) channel.writeFully(chunk.bytes)
                    // 写完才回执：插件的下一块不会早于这里
                    chunk.ack.complete(Unit)
                    if (chunk.eof) break
                }
            }
        }
    }

    private class WsSession(
        val pluginId: Long,
        val id: String,
        val request: HttpWsOpenRequest,
    ) {
        val channel = Channel<HttpWsPullReply>(1)
        val outbound = Channel<HttpWsFrame>(32)

        @Volatile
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

    /** 一次拉取结果；[meta] 只在 `head` / `error` 帧里非空。 */
    private class PullFrame(
        val flags: Int,
        val meta: ByteArray = ByteArray(0),
        val body: ByteArray = ByteArray(0),
    ) {

        fun encode(): ByteArray = BinaryFrame.encode(flags, meta, body)
    }

    // ——— 工具 ———

    private fun newId(prefix: String): String = "$prefix${sequence.incrementAndGet()}"

    private fun permitOf(pluginId: Long): Semaphore =
        permits.getOrPut(pluginId) { Semaphore(MAX_CONCURRENCY) }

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

    /** 出站中间件决策：可改请求头、短路合成响应或拒绝。 */
    private suspend fun middleware(
        url: String,
        method: String,
        headers: Map<String, String>,
        pluginId: Long,
        traceId: String,
    ): MiddlewarePipeline.OutboundOutcome = MiddlewarePipeline.outbound(
        MiddlewareRequest(
            phase = MiddlewarePhase.OUTBOUND,
            method = method,
            path = pathOf(url),
            query = queryOf(url),
            headers = headers,
            host = hostOf(url),
            traceId = traceId,
            pluginId = pluginId.toULong(),
            url = url,
        ),
    )

    private fun pathOf(url: String): String {
        val raw = runCatching { URI(url).rawPath }.getOrNull()
        return raw?.takeIf { it.isNotEmpty() } ?: "/"
    }

    private fun queryOf(url: String): Map<String, List<String>> {
        val raw = runCatching { URI(url).rawQuery }.getOrNull()
        if (raw.isNullOrEmpty()) return emptyMap()
        return raw.split('&')
            .filter { it.isNotEmpty() }
            .groupBy(
                keySelector = { it.substringBefore('=') },
                valueTransform = { part ->
                    val value = if (part.contains('=')) part.substringAfter('=') else ""
                    runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
                },
            )
    }

    private fun hostOf(url: String): String =
        url.substringAfter("://", url).substringBefore('/').substringBefore('?')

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
}
