package moe.lolosia.keel.api.worker

import kotlinx.cinterop.CPointer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import moe.lolosia.keel.abi.c.KeelLock
import moe.lolosia.keel.abi.c.keel_lock_acquire
import moe.lolosia.keel.abi.c.keel_lock_create
import moe.lolosia.keel.abi.c.keel_lock_release
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.host.WsCloseRequest
import moe.lolosia.keel.api.host.WsFrameRequest
import moe.lolosia.keel.api.host.WsOpenRequest
import moe.lolosia.keel.api.host.WsSendRequest
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.web.WebSocketContext
import moe.lolosia.keel.api.web.WebSocketFrame

/**
 * 插件侧 WebSocket 会话表。
 *
 * 事件（打开 / 帧 / 关闭）在 Worker 线程上到达，handler 协程跑在 compute 上，
 * 因此会话表用互斥量保护。入站帧进有界队列：插件消费不过来时直接关会话，
 * 不把内存堆到 OOM。
 */
internal object PluginWebSockets {

    /** 每个会话最多缓存的入站帧数。 */
    private const val INBOX_FRAMES = 64

    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建 WebSocket 会话锁失败")

    private val sessions = mutableMapOf<String, Session>()

    private class Session(val wsId: String) {
        val incoming: Channel<WebSocketFrame?> = Channel(INBOX_FRAMES)
    }

    private inline fun <T> withLock(block: () -> T): T {
        keel_lock_acquire(lock)
        try {
            return block()
        } finally {
            keel_lock_release(lock)
        }
    }

    /** 停用 / 重载：关闭全部会话，等 Host 侧清理连接。 */
    fun reset() {
        val all = withLock {
            val snapshot = sessions.values.toList()
            sessions.clear()
            snapshot
        }
        all.forEach { it.incoming.close() }
    }

    /** Host 握手完成：启动 handler 协程。 */
    fun open(payload: ByteArray) {
        val request = ServiceWire.decode(WsOpenRequest.serializer(), payload)
        val plugin = PluginWorker.pluginContext ?: return
        val handler = PluginRoutes.webSocketHandler(request.routeId)
        if (handler == null) {
            Log.warn("WebSocket 路由不存在：${request.routeId}")
            post(request.wsId, close = true, code = 1011, reason = "websocket route not found")
            return
        }

        val session = Session(request.wsId)
        withLock { sessions[request.wsId] = session }
        WorkerScope.launch {
            val ctx = WebSocketContextImpl(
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
                withLock { sessions.remove(request.wsId) }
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
        val session = withLock { sessions[frame.wsId] } ?: return
        val result = session.incoming.trySend(WebSocketFrame(frame.type, frame.data))
        if (result.isSuccess) return

        // 插件消费过慢：关掉会话，避免把入站帧无限堆在内存里
        Log.warn("WebSocket 入站帧积压，关闭会话 ${frame.wsId}")
        withLock { sessions.remove(frame.wsId) }
        session.incoming.close()
        post(frame.wsId, close = true, code = 1013, reason = "plugin is too slow")
    }

    /** Host 通知会话已关闭。 */
    fun close(payload: ByteArray) {
        val request = ServiceWire.decode(WsCloseRequest.serializer(), payload)
        val session = withLock { sessions.remove(request.wsId) } ?: return
        session.incoming.close()
    }

    /** 主动向 Host 发关闭帧；用于 handler 缺失 / 消费过慢等本地失败。 */
    private fun post(wsId: String, close: Boolean, code: Int, reason: String) {
        val host = PluginWorker.pluginContext?.host ?: return
        val request = WsSendRequest(wsId = wsId, close = close, code = code, reason = reason)
        host.post(HostSubjects.WS_SEND, ServiceWire.encode(WsSendRequest.serializer(), request))
    }
}
