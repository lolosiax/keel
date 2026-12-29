package moe.lolosia.keel.api.worker

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.error.WrongThreadException
import moe.lolosia.keel.api.web.Context
import moe.lolosia.keel.api.web.GeneratedRoutes
import moe.lolosia.keel.api.web.HttpRequest
import moe.lolosia.keel.api.web.HttpResponse
import moe.lolosia.keel.api.web.HttpRouteResponse
import moe.lolosia.keel.api.web.HttpStreamChunk
import moe.lolosia.keel.api.web.HttpStreamWire
import moe.lolosia.keel.api.web.PermissionNode
import moe.lolosia.keel.api.web.ResponseBody
import moe.lolosia.keel.api.web.RouteDescriptor
import moe.lolosia.keel.api.web.RouteRegistration
import moe.lolosia.keel.api.web.Routes
import moe.lolosia.keel.api.web.UserSnapshot
import moe.lolosia.keel.api.web.WebSocketContext
import moe.lolosia.keel.abi.jvm.KeelProtocol

/** 插件侧路由表。 */
internal object JvmRoutes : Routes {

    private class Entry(
        val descriptor: RouteDescriptor,
        val handler: suspend (Context) -> HttpResponse,
    )

    private class WsEntry(
        val descriptor: RouteDescriptor,
        val handler: suspend (WebSocketContext) -> Unit,
    )

    private val entries = mutableListOf<Entry>()
    private val wsEntries = mutableListOf<WsEntry>()
    private var permissions: List<PermissionNode> = emptyList()

    fun reset() {
        entries.clear()
        wsEntries.clear()
        permissions = emptyList()
    }

    override fun register(descriptor: RouteDescriptor, handler: suspend (Context) -> HttpResponse) {
        requireWorker("ctx.routes.register")
        entries.removeAll { it.descriptor.routeId == descriptor.routeId }
        entries += Entry(descriptor, handler)
    }

    override fun registerWebSocket(
        path: String,
        permissions: List<String>,
        handler: suspend (WebSocketContext) -> Unit,
    ) {
        requireWorker("ctx.routes.registerWebSocket")
        val routeId = "ws:$path"
        wsEntries.removeAll { it.descriptor.routeId == routeId }
        wsEntries += WsEntry(
            descriptor = RouteDescriptor(
                method = "GET",
                path = path,
                routeId = routeId,
                permissions = permissions,
                websocket = true,
            ),
            handler = handler,
        )
    }

    private fun requireWorker(site: String) {
        if (!JvmThreads.isWorker()) {
            throw WrongThreadException(
                site,
                "路由只能在 Worker 线程注册；在协程里请用 ctx.onWorker { $site(...) }",
            )
        }
    }

    fun applyGenerated(generated: GeneratedRoutes) {
        generated.register(this)
        permissions = generated.permissions()
    }

    fun publish() {
        val registration = RouteRegistration(
            routes = entries.map { it.descriptor } + wsEntries.map { it.descriptor },
            permissions = permissions,
        )
        JvmHostLink.post(
            KeelProtocol.SUBJECT_ROUTE_REGISTER,
            Json.encodeToString(registration).encodeToByteArray(),
        )
    }

    suspend fun dispatch(
        plugin: PluginContext,
        routeId: String,
        request: HttpRequest,
        pathParameters: Map<String, String>,
        user: UserSnapshot?,
    ): HttpResponse {
        val entry = entries.firstOrNull { it.descriptor.routeId == routeId }
            ?: return HttpResponse(status = 404, body = ResponseBody.Text("route not found: $routeId"))
        val context = JvmRequestContext(plugin, request, pathParameters, user)
        try {
            return entry.handler(context)
        } finally {
            runCatching { context.destroy() }
                .onFailure { Log.error("Context 销毁失败", cause = it) }
        }
    }

    fun webSocketHandler(routeId: String): (suspend (WebSocketContext) -> Unit)? =
        wsEntries.firstOrNull { it.descriptor.routeId == routeId }?.handler

    fun toWire(response: HttpResponse): HttpRouteResponse {
        var streamId: String? = null
        val (contentType, body) = when (val b = response.body) {
            ResponseBody.Empty -> "text/plain; charset=utf-8" to ByteArray(0)
            is ResponseBody.Text -> b.contentType to b.text.encodeToByteArray()
            is ResponseBody.Bytes -> b.contentType to b.bytes
            is ResponseBody.Stream -> {
                streamId = JvmHttpStreams.open(b.flow)
                b.contentType to ByteArray(0)
            }
        }
        return HttpRouteResponse(response.status, contentType, body, response.headers, streamId)
    }
}

/** 流式响应的会话表；Host 按 streamId 逐块拉取。 */
internal object JvmHttpStreams {

    private class Session(val job: Job, val channel: Channel<ByteArray>)

    private const val MAX_CHUNK = 1024 * 1024
    private const val PULL_WAIT_MS = 2_000L

    private val sessions = ConcurrentHashMap<String, Session>()
    private val nextId = AtomicLong(0)

    fun open(flow: Flow<ByteArray>): String {
        val id = "s${nextId.incrementAndGet()}"
        val channel = Channel<ByteArray>(capacity = 1)
        val job = JvmWorker.scope.launch {
            try {
                flow.collect { chunk ->
                    if (chunk.isEmpty()) return@collect
                    var offset = 0
                    while (offset < chunk.size) {
                        val end = minOf(chunk.size, offset + MAX_CHUNK)
                        channel.send(chunk.copyOfRange(offset, end))
                        offset = end
                    }
                }
                channel.close()
            } catch (e: CancellationException) {
                channel.cancel(e)
                throw e
            } catch (t: Throwable) {
                Log.warn("HTTP 流提前结束：${t.message}", tag = "Http")
                channel.close(t)
            }
        }
        sessions[id] = Session(job, channel)
        return id
    }

    suspend fun pull(id: String, maxBytes: Int): HttpStreamChunk {
        val session = sessions[id] ?: return HttpStreamChunk(eof = true)
        val limit = if (maxBytes > 0) minOf(maxBytes, MAX_CHUNK) else MAX_CHUNK
        val result = withTimeoutOrNull(PULL_WAIT_MS) { session.channel.receiveCatching() }
            ?: return HttpStreamChunk(pending = true)
        val chunk = result.getOrNull()
        if (chunk == null) {
            sessions.remove(id)
            session.job.cancel()
            val cause = result.exceptionOrNull()
            if (cause != null && cause !is CancellationException) throw cause
            return HttpStreamChunk(eof = true)
        }
        if (chunk.size > limit) {
            // 简单实现：把剩余部分留在 channel 之外会丢数据，这里直接整块返回
            return HttpStreamChunk(bytes = chunk)
        }
        return HttpStreamChunk(bytes = chunk)
    }

    fun close(id: String) {
        val session = sessions.remove(id) ?: return
        session.job.cancel()
        session.channel.cancel()
    }

    fun reset() {
        sessions.values.forEach {
            it.job.cancel()
            it.channel.cancel()
        }
        sessions.clear()
    }
}
