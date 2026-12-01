package moe.lolosia.keel.api.http

import kotlinx.serialization.Serializable

/** 插件 → Host：建立一条出站 WebSocket。 */
@Serializable
data class HttpWsOpenRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val timeoutMillis: Long = 30_000,
)

/** Host → 插件：连接已登记，后续用 [streamId] 收发。 */
@Serializable
data class HttpWsOpenReply(val streamId: String)

/** 一个 WebSocket 帧；[text] 为 false 时按二进制处理。 */
@Serializable
data class HttpWsFrame(
    val text: Boolean = true,
    val data: ByteArray = ByteArray(0),
)

/** 插件 → Host：拉取下行帧；Host 无数据时最长等待后回 `pending`。 */
@Serializable
data class HttpWsPullRequest(val streamId: String)

/** Host → 插件：一批下行帧；[eof] 表示连接已关闭。 */
@Serializable
data class HttpWsPullReply(
    val frames: List<HttpWsFrame> = emptyList(),
    val eof: Boolean = false,
    val pending: Boolean = false,
    val error: Boolean = false,
    val message: String = "",
)

/** 插件 → Host：发送一个帧（连接未建立时入队等连接）。 */
@Serializable
data class HttpWsSendRequest(
    val streamId: String,
    val frame: HttpWsFrame,
)

/** 插件 → Host：主动关闭出站 WebSocket。 */
@Serializable
data class HttpWsCloseRequest(
    val streamId: String,
    val code: Int = 1000,
    val reason: String = "",
)
