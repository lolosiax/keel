package moe.lolosia.keel.api.host

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.web.HttpRequest
import moe.lolosia.keel.api.web.UserSnapshot
import moe.lolosia.keel.api.web.WebSocketFrameType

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

/** Host → 插件：一个入站数据帧（分片已在 Host 侧重组）。 */
@Serializable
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
 */
@Serializable
data class WsSendRequest(
    val wsId: String,
    val type: WebSocketFrameType? = null,
    val data: ByteArray = ByteArray(0),
    val close: Boolean = false,
    val code: Int = 1000,
    val reason: String = "",
)
