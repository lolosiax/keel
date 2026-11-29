package moe.lolosia.keel.host.ws

import io.ktor.server.application.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlin.concurrent.Volatile
import kotlinx.cinterop.CPointer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.lolosia.keel.abi.c.KEEL_EVENT_COMMAND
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
import moe.lolosia.keel.api.web.HttpRequest
import moe.lolosia.keel.api.web.UserSnapshot
import moe.lolosia.keel.api.web.WebSocketFrameType
import moe.lolosia.keel.host.HostHttpSupport
import moe.lolosia.keel.host.plugin.PluginNames
import moe.lolosia.keel.host.plugin.pushToPlugin
import moe.lolosia.keel.host.route.RouteMatch
import io.ktor.http.HttpStatusCode
import io.ktor.util.reflect.typeInfo
import kotlin.random.Random

/**
 * Host 侧的 WebSocket 会话转发。
 *
 * 握手由 Ktor 完成；握手成功后向插件推 `WS_OPEN`，之后：
 * - 客户端帧 → `WS_FRAME`（分片在 Host 侧重组）；
 * - 插件帧 → `WS_SEND` 请求，写进会话的发送队列；
 * - 任一侧关闭 → 对端收到 `WS_CLOSE`。
 *
 * 插件侧消费不过来时，[pushToPlugin] 的有界队列会阻塞读取协程，
 * 背压直接传回客户端；插件被停用时 [closeAll] 断开它的全部会话。
 */
internal object HostWebSockets {

    /** 每个会话缓存的待发帧数；满了说明客户端读得太慢，`WS_SEND` 会直接报错。 */
    private const val OUTGOING_FRAMES = 64

    /** 单条消息（含重组后的分片）的字节上限。 */
    private const val MAX_MESSAGE_BYTES = 16 * 1024 * 1024

    /** 向插件投递事件时的等待上限；超时视为插件不可用。 */
    private const val PUSH_TIMEOUT_MS = 2000u

    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建 WebSocket 会话锁失败")

    private val connections = mutableMapOf<String, Connection>()

    private inline fun <T> withLock(block: () -> T): T {
        keel_lock_acquire(lock)
        try {
            return block()
        } finally {
            keel_lock_release(lock)
        }
    }

    private class Connection(
        val wsId: String,
        val pluginId: ULong,
        val outgoing: Channel<WsSendRequest>,
    ) {
        /** serve 启动后写入，供 [closeAll] 直接取消；读写都在不同线程，用 volatile。 */
        @Volatile
        var job: Job? = null
    }

    /** 处理一次已匹配、已鉴权的升级请求。 */
    suspend fun handle(
        call: ApplicationCall,
        match: RouteMatch,
        request: HttpRequest,
        user: UserSnapshot?,
    ) {
        val wsId = newId()
        val connection = Connection(wsId, match.pluginId, Channel(OUTGOING_FRAMES))
        withLock { connections[wsId] = connection }

        val open = Json.encodeToString(
            WsOpenRequest.serializer(),
            WsOpenRequest(
                wsId = wsId,
                routeId = match.routeId,
                pathParameters = match.pathParameters,
                request = request,
                user = user,
            ),
        ).encodeToByteArray()
        val pushed = pushToPlugin(
            pluginId = match.pluginId,
            kind = KEEL_EVENT_COMMAND.toInt(),
            subject = HostSubjects.WS_OPEN.toULong(),
            correlation = 0uL,
            payload = open,
            timeoutMs = PUSH_TIMEOUT_MS,
        )
        if (!pushed) {
            withLock { connections.remove(wsId) }
            HostHttpSupport.respondFailure(
                call,
                HttpStatusCode.ServiceUnavailable,
                "插件 ${PluginNames.of(match.pluginId)} 未准备好 WebSocket",
            )
            return
        }

        val upgrade = WebSocketUpgrade(call) { serve(this, connection) }
        call.respond(upgrade, typeInfo<WebSocketUpgrade>())
    }

    /** 插件 → Host：发送帧或关闭会话；会话不存在 / 队列满时抛给插件。 */
    fun send(request: WsSendRequest) {
        val connection = withLock { connections[request.wsId] }
            ?: throw IllegalArgumentException("WebSocket 会话不存在或已关闭：${request.wsId}")
        if (connection.outgoing.trySend(request).isFailure) {
            throw IllegalStateException("WebSocket 发送队列已满：${request.wsId}")
        }
    }

    /** 插件停用 / 重载：断开它的全部会话。 */
    fun closeAll(pluginId: ULong) {
        val closing = withLock {
            val matched = connections.values.filter { it.pluginId == pluginId }
            matched.forEach { connections.remove(it.wsId) }
            matched
        }
        closing.forEach { connection ->
            connection.outgoing.close()
            connection.job?.cancel()
        }
    }

    /** 会话主循环：一个读协程 + 一个写协程，任一侧结束都会收尾。 */
    private suspend fun serve(session: WebSocketSession, connection: Connection) {
        connection.job = session.coroutineContext[Job]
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
            withLock { connections.remove(connection.wsId) }
        }
    }

    /** 收客户端帧：控制帧就地处理，数据帧重组后推给插件。 */
    private suspend fun readLoop(session: WebSocketSession, connection: Connection) {
        var textFragments: ByteArray? = null
        var binaryFragments: ByteArray? = null

        // 分片先拼接；超过单条消息上限返回 null，由调用方关会话
        fun merged(current: ByteArray?, data: ByteArray): ByteArray? {
            val next = if (current == null) data else current + data
            return next.takeIf { it.size <= MAX_MESSAGE_BYTES }
        }

        try {
            for (frame in session.incoming) {
                when (frame) {
                    is Frame.Ping -> session.send(Frame.Pong(frame.data))
                    is Frame.Pong -> Unit
                    is Frame.Close -> {
                        val reason = frame.readReason()
                        // 回一个关闭帧完成握手，再通知插件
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
            Log.debug("WebSocket 读取结束：${t.message}", tag = "WS")
        }
        // 客户端异常断开（没有关闭帧）
        notifyClose(connection, 1006, "connection closed")
    }

    private suspend fun tooBig(session: WebSocketSession, connection: Connection) {
        Log.warn("WebSocket 消息超过 ${MAX_MESSAGE_BYTES} 字节，关闭会话 ${connection.wsId}", tag = "WS")
        notifyClose(connection, 1009, "message too big")
        session.close(CloseReason(CloseReason.Codes.TOO_BIG, "message too big"))
    }

    /** 写插件下发的帧；收到 close 或队列关闭即结束。 */
    private suspend fun writerLoop(session: WebSocketSession, connection: Connection) {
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
            Log.debug("WebSocket 写出结束：${t.message}", tag = "WS")
        }
    }

    private fun pushFrame(connection: Connection, type: WebSocketFrameType, data: ByteArray): Boolean {
        val payload = Json.encodeToString(
            WsFrameRequest.serializer(),
            WsFrameRequest(connection.wsId, type, data),
        ).encodeToByteArray()
        val pushed = pushToPlugin(
            pluginId = connection.pluginId,
            kind = KEEL_EVENT_COMMAND.toInt(),
            subject = HostSubjects.WS_FRAME.toULong(),
            correlation = 0uL,
            payload = payload,
            timeoutMs = PUSH_TIMEOUT_MS,
        )
        if (!pushed) {
            Log.warn("WebSocket 帧未能投递给插件 ${PluginNames.of(connection.pluginId)}", tag = "WS")
        }
        return pushed
    }

    private fun notifyClose(connection: Connection, code: Int, reason: String) {
        val payload = Json.encodeToString(
            WsCloseRequest.serializer(),
            WsCloseRequest(connection.wsId, code, reason),
        ).encodeToByteArray()
        pushToPlugin(
            pluginId = connection.pluginId,
            kind = KEEL_EVENT_COMMAND.toInt(),
            subject = HostSubjects.WS_CLOSE.toULong(),
            correlation = 0uL,
            payload = payload,
            timeoutMs = PUSH_TIMEOUT_MS,
        )
    }

    private fun newId(): String =
        "w" + Random.nextLong().toULong().toString(16) +
            Random.nextLong().toULong().toString(16)
}
