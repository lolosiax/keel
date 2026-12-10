package moe.lolosia.keel.api.worker

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.host.WsCloseRequest
import moe.lolosia.keel.api.host.WsFrameRequest
import moe.lolosia.keel.api.host.WsOpenRequest
import moe.lolosia.keel.api.host.WsSendRequest
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.web.HttpRequest
import moe.lolosia.keel.api.web.UserSnapshot
import moe.lolosia.keel.api.web.WebSocketContext
import moe.lolosia.keel.api.web.WebSocketFrame
import moe.lolosia.keel.api.web.WebSocketFrameType
import moe.lolosia.keel.api.web.requireWebRequest

/**
 * 插件侧 WebSocket 会话表。
 *
 * 事件（打开 / 帧 / 关闭）由 Worker 线程分发，handler 协程跑在 compute 上，
 * 因此会话表用并发 Map 保护。入站帧进有界队列：插件消费不过来时直接关会话，
 * 不把内存堆到 OOM。
 */
internal object JvmWebSockets {

    /** 每个会话最多缓存的入站帧数。 */
    private const val INBOX_FRAMES = 64

    private class Session {
        val incoming: Channel<WebSocketFrame?> = Channel(INBOX_FRAMES)
    }

    private val sessions = ConcurrentHashMap<String, Session>()

    /** 停用 / 重载：关闭全部会话，等 Host 侧清理连接。 */
    fun reset() {
        val all = sessions.values.toList()
        sessions.clear()
        all.forEach { it.incoming.close() }
    }

    /** Host 握手完成：启动 handler 协程。 */
    fun open(payload: ByteArray) {
        val request = ServiceWire.decode(WsOpenRequest.serializer(), payload)
        val plugin = JvmWorker.context ?: return
        val handler = JvmRoutes.webSocketHandler(request.routeId)
        if (handler == null) {
            Log.warn("WebSocket 路由不存在：${request.routeId}")
            post(request.wsId, close = true, code = 1011, reason = "websocket route not found")
            return
        }

        val session = Session()
        sessions[request.wsId] = session
        JvmWorker.scope.launch {
            val ctx = JvmWebSocketContext(
                plugin = plugin,
                wsId = request.wsId,
                request = request.request,
                pathParameters = request.pathParameters,
                user = request.user,
                incoming = session.incoming,
            )
            try {
                handler(ctx)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.error("WebSocket 处理失败（${request.wsId}）", cause = t)
                runCatching { ctx.close(1011, t.message ?: "plugin error") }
            } finally {
                sessions.remove(request.wsId)
                session.incoming.close()
                // handler 正常返回也要让 Host 结束会话；close 幂等
                runCatching { ctx.close() }
                runCatching { ctx.destroy() }
            }
        }
    }

    /** Host 转发来的一帧。 */
    fun frame(payload: ByteArray) {
        val frame = ServiceWire.decode(WsFrameRequest.serializer(), payload)
        val session = sessions[frame.wsId] ?: return
        val result = session.incoming.trySend(WebSocketFrame(frame.type, frame.data))
        if (result.isSuccess) return

        // 插件消费过慢：关掉会话，避免把入站帧无限堆在内存里
        Log.warn("WebSocket 入站帧积压，关闭会话 ${frame.wsId}")
        sessions.remove(frame.wsId)
        session.incoming.close()
        post(frame.wsId, close = true, code = 1013, reason = "plugin is too slow")
    }

    /** Host 通知会话已关闭。 */
    fun close(payload: ByteArray) {
        val request = ServiceWire.decode(WsCloseRequest.serializer(), payload)
        val session = sessions.remove(request.wsId) ?: return
        session.incoming.close()
    }

    /** 主动向 Host 发关闭帧；用于 handler 缺失 / 消费过慢等本地失败。 */
    private fun post(wsId: String, close: Boolean, code: Int, reason: String) {
        val request = WsSendRequest(wsId = wsId, close = close, code = code, reason = reason)
        JvmHostLink.post(
            HostSubjects.WS_SEND,
            ServiceWire.encode(WsSendRequest.serializer(), request),
        )
    }
}

/**
 * WebSocket 会话的插件侧上下文。
 *
 * 复用请求上下文的组件表（请求快照、组件挂载、`destroy` 级联），
 * 额外接上入站帧队列与 Host 的发送通道。
 */
internal class JvmWebSocketContext(
    plugin: PluginContext,
    private val wsId: String,
    request: HttpRequest,
    pathParameters: Map<String, String>,
    user: UserSnapshot?,
    private val incoming: Channel<WebSocketFrame?>,
) : JvmRequestContext(plugin, request, pathParameters, user), WebSocketContext {

    override suspend fun request(): HttpRequest = requireWebRequest().request()

    override suspend fun pathParameters(): Map<String, String> = requireWebRequest().pathParameters()

    override suspend fun user(): UserSnapshot? = requireWebRequest().user()

    override suspend fun receive(): WebSocketFrame? = incoming.receiveCatching().getOrNull()

    override suspend fun sendText(text: String) {
        send(WsSendRequest(wsId, WebSocketFrameType.TEXT, text.encodeToByteArray()))
    }

    override suspend fun sendBinary(bytes: ByteArray) {
        send(WsSendRequest(wsId, WebSocketFrameType.BINARY, bytes))
    }

    override suspend fun close(code: Int, reason: String) {
        try {
            send(WsSendRequest(wsId, close = true, code = code, reason = reason))
        } finally {
            incoming.close()
        }
    }

    private suspend fun send(request: WsSendRequest) {
        JvmHostLink.requestAsync(
            HostSubjects.WS_SEND,
            ServiceWire.encode(WsSendRequest.serializer(), request),
        )
    }
}
