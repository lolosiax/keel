package moe.lolosia.keel.host.jvm

import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readReason
import io.ktor.websocket.send
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.host.WsCloseRequest
import moe.lolosia.keel.api.host.WsFrameRequest
import moe.lolosia.keel.api.host.WsOpenRequest
import moe.lolosia.keel.api.host.WsSendRequest
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.web.HttpRequest
import moe.lolosia.keel.api.web.RouteDescriptor
import moe.lolosia.keel.api.web.UserSnapshot
import moe.lolosia.keel.api.web.WebSocketFrameType

/**
 * Host 侧 WebSocket 会话转发（JVM 调试版）。
 *
 * 握手由 Ktor 完成；握手成功后向插件推 `WS_OPEN`，之后：
 * - 客户端帧 → `WS_FRAME`（分片在 Host 侧重组）；
 * - 插件帧 → `WS_SEND` 请求，写进会话的发送队列；
 * - 任一侧关闭 → 对端收到 `WS_CLOSE`。
 *
 * 与 Native 的 `HostWebSockets` 语义一致，只是通道换成线程安全队列 + 协程。
 */
internal class JvmWebSockets(private val host: JvmHost) {

    /** 每个会话缓存的待发帧数；满了说明客户端读得太慢，`WS_SEND` 会直接报错。 */
    private val outgoingFrames = 64

    /** 单条消息（含重组后的分片）的字节上限。 */
    private val maxMessageBytes = 16 * 1024 * 1024

    private class Connection(
        val wsId: String,
        val pluginId: Long,
        val outgoing: Channel<WsSendRequest>,
    )

    private val connections = ConcurrentHashMap<String, Connection>()
    private val nextId = AtomicLong(0)

    /** 处理一次已匹配的升级请求；会话结束时返回。 */
    suspend fun serve(
        session: DefaultWebSocketServerSession,
        plugin: JvmLoadedPlugin,
        route: RouteDescriptor,
        request: HttpRequest,
        pathParameters: Map<String, String>,
        user: UserSnapshot?,
    ) {
        val wsId = "w${nextId.incrementAndGet()}"
        val connection = Connection(wsId, plugin.moduleId, Channel(outgoingFrames))
        connections[wsId] = connection

        host.deliverOneWay(
            plugin.moduleId,
            HostSubjects.WS_OPEN,
            ServiceWire.encode(
                WsOpenRequest.serializer(),
                WsOpenRequest(
                    wsId = wsId,
                    routeId = route.routeId,
                    pathParameters = pathParameters,
                    request = request,
                    user = user,
                ),
            ),
        )

        try {
            coroutineScope {
                val done = CompletableDeferred<Unit>()
                val writer = launch {
                    try {
                        writerLoop(session, connection)
                    } finally {
                        done.complete(Unit)
                    }
                }
                val reader = launch {
                    try {
                        readLoop(session, connection)
                    } finally {
                        done.complete(Unit)
                    }
                }
                done.await()
                // 对端已经结束：另一侧不必再等
                writer.cancel()
                reader.cancel()
                connection.outgoing.close()
            }
        } finally {
            connections.remove(wsId)
        }
    }

    /** 插件 → Host：发送帧或关闭会话；会话不存在 / 队列满时抛给插件。 */
    fun send(request: WsSendRequest) {
        val connection = connections[request.wsId]
            ?: throw IllegalArgumentException("WebSocket 会话不存在或已关闭：${request.wsId}")
        if (connection.outgoing.trySend(request).isFailure) {
            throw IllegalStateException("WebSocket 发送队列已满：${request.wsId}")
        }
    }

    /** 插件停用 / 重载：断开它的全部会话。 */
    fun closeAll(pluginId: Long) {
        val closing = connections.values.filter { it.pluginId == pluginId }
        closing.forEach { connection ->
            connections.remove(connection.wsId)
            connection.outgoing.close()
        }
    }

    /** 收客户端帧：控制帧就地处理，数据帧重组后推给插件。 */
    private suspend fun readLoop(session: DefaultWebSocketServerSession, connection: Connection) {
        var textFragments: ByteArray? = null
        var binaryFragments: ByteArray? = null

        // 分片先拼接；超过单条消息上限返回 null，由调用方关会话
        fun merged(current: ByteArray?, data: ByteArray): ByteArray? {
            val next = if (current == null) data else current + data
            return next.takeIf { it.size <= maxMessageBytes }
        }

        try {
            for (frame in session.incoming) {
                when (frame) {
                    is Frame.Ping -> session.send(Frame.Pong(frame.data))
                    is Frame.Pong -> Unit
                    is Frame.Close -> {
                        val reason = frame.readReason()
                        session.close(reason ?: CloseReason(CloseReason.Codes.NORMAL, ""))
                        notifyClose(connection, reason?.code?.toInt() ?: 1000, reason?.message ?: "")
                        return
                    }

                    is Frame.Text -> {
                        val data = if (frame.fin && textFragments == null) {
                            frame.data
                        } else {
                            val next = merged(textFragments, frame.data)
                            if (next == null) {
                                tooBig(session, connection)
                                return
                            }
                            textFragments = if (frame.fin) null else next
                            if (frame.fin) next else null
                        }
                        if (data != null && !pushFrame(connection, WebSocketFrameType.TEXT, data)) return
                    }

                    is Frame.Binary -> {
                        val data = if (frame.fin && binaryFragments == null) {
                            frame.data
                        } else {
                            val next = merged(binaryFragments, frame.data)
                            if (next == null) {
                                tooBig(session, connection)
                                return
                            }
                            binaryFragments = if (frame.fin) null else next
                            if (frame.fin) next else null
                        }
                        if (data != null && !pushFrame(connection, WebSocketFrameType.BINARY, data)) return
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            host.warn("WebSocket 读取结束：${t.message}")
        }
        // 客户端异常断开（没有关闭帧）
        notifyClose(connection, 1006, "connection closed")
    }

    private suspend fun tooBig(session: DefaultWebSocketServerSession, connection: Connection) {
        host.warn("WebSocket 消息超过 $maxMessageBytes 字节，关闭会话 ${connection.wsId}")
        notifyClose(connection, 1009, "message too big")
        session.close(CloseReason(CloseReason.Codes.TOO_BIG, "message too big"))
    }

    /** 写插件下发的帧；收到 close 或队列关闭即结束。 */
    private suspend fun writerLoop(session: DefaultWebSocketServerSession, connection: Connection) {
        try {
            while (true) {
                val message = connection.outgoing.receiveCatching().getOrNull() ?: break
                if (message.close) {
                    val code = message.code.toShort()
                    session.close(
                        CloseReason(
                            if (code in 1000..4999) code else CloseReason.Codes.NORMAL.code,
                            message.reason.take(120),
                        ),
                    )
                    break
                }
                when (message.type) {
                    WebSocketFrameType.TEXT -> session.send(Frame.Text(true, message.data))
                    WebSocketFrameType.BINARY -> session.send(Frame.Binary(true, message.data))
                    null -> Unit
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            host.warn("WebSocket 写出结束：${t.message}")
        }
    }

    private fun pushFrame(connection: Connection, type: WebSocketFrameType, data: ByteArray): Boolean {
        host.deliverOneWay(
            connection.pluginId,
            HostSubjects.WS_FRAME,
            ServiceWire.encode(
                WsFrameRequest.serializer(),
                WsFrameRequest(connection.wsId, type, data),
            ),
        )
        return true
    }

    private fun notifyClose(connection: Connection, code: Int, reason: String) {
        host.deliverOneWay(
            connection.pluginId,
            HostSubjects.WS_CLOSE,
            ServiceWire.encode(
                WsCloseRequest.serializer(),
                WsCloseRequest(connection.wsId, code, reason),
            ),
        )
    }
}
