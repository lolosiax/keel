package moe.lolosia.keel.api.host

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.web.HttpRequest
import moe.lolosia.keel.api.web.UserSnapshot
import moe.lolosia.keel.api.web.WebSocketFrameType
import moe.lolosia.keel.api.wire.BinaryFrame

/**
 * Host → 插件：WebSocket 握手完成，插件据此启动会话 handler。
 *
 * 会话建立后，客户端帧以 `WS_FRAME` 推送、关闭以 `WS_CLOSE` 推送；
 * 三个事件走同一个插件收件箱，顺序与到达顺序一致。
 */
@Serializable
data class WsOpenRequest(
    val wsId: String,
    val routeId: String,
    val pathParameters: Map<String, String> = emptyMap(),
    val request: HttpRequest,
    val user: UserSnapshot? = null,
)

/**
 * Host → 插件：一个入站数据帧（分片已在 Host 侧重组）。
 *
 * 线格式见 [WsFrameWire]：`wsId` / `type` 进 CBOR 头，帧内容走原始字节段。
 */
data class WsFrameRequest(
    val wsId: String,
    val type: WebSocketFrameType,
    val data: ByteArray,
)

/** Host → 插件：会话已关闭，插件应结束 handler。 */
@Serializable
data class WsCloseRequest(
    val wsId: String,
    val code: Int = 1000,
    val reason: String = "",
)

/**
 * 插件 → Host：发送一个数据帧，或主动关闭会话。
 *
 * [close] 为 true 时 [type] / [data] 被忽略；Host 发出关闭帧后结束会话。
 * 线格式见 [WsSendWire]：控制字段进 CBOR 头，帧内容走原始字节段。
 */
data class WsSendRequest(
    val wsId: String,
    val type: WebSocketFrameType? = null,
    val data: ByteArray = ByteArray(0),
    val close: Boolean = false,
    val code: Int = 1000,
    val reason: String = "",
)

/** [WsFrameRequest] 的控制字段；帧内容走原始字节段。 */
@Serializable
internal data class WsFrameMeta(
    val wsId: String,
    val type: WebSocketFrameType,
)

/** 入站 WebSocket 数据帧（Host → 插件）的线格式。 */
object WsFrameWire {

    fun encode(request: WsFrameRequest): ByteArray {
        val meta = ServiceWire.encode(
            WsFrameMeta.serializer(),
            WsFrameMeta(wsId = request.wsId, type = request.type),
        )
        return BinaryFrame.encode(0, meta, request.data)
    }

    fun decode(payload: ByteArray): WsFrameRequest {
        val frame = BinaryFrame.decode(payload)
        val meta = ServiceWire.decode(WsFrameMeta.serializer(), frame.meta)
        return WsFrameRequest(wsId = meta.wsId, type = meta.type, data = frame.body)
    }
}

/** [WsSendRequest] 的控制字段；帧内容走原始字节段。 */
@Serializable
internal data class WsSendMeta(
    val wsId: String,
    val type: WebSocketFrameType? = null,
    val close: Boolean = false,
    val code: Int = 1000,
    val reason: String = "",
)

/** 出站 WebSocket 数据帧（插件 → Host）的线格式。 */
object WsSendWire {

    fun encode(request: WsSendRequest): ByteArray {
        val meta = ServiceWire.encode(
            WsSendMeta.serializer(),
            WsSendMeta(
                wsId = request.wsId,
                type = request.type,
                close = request.close,
                code = request.code,
                reason = request.reason,
            ),
        )
        return BinaryFrame.encode(0, meta, request.data)
    }

    fun decode(payload: ByteArray): WsSendRequest {
        val frame = BinaryFrame.decode(payload)
        val meta = ServiceWire.decode(WsSendMeta.serializer(), frame.meta)
        return WsSendRequest(
            wsId = meta.wsId,
            type = meta.type,
            data = frame.body,
            close = meta.close,
            code = meta.code,
            reason = meta.reason,
        )
    }
}
