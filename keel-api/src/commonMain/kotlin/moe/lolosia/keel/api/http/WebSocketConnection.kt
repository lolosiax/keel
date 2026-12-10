package moe.lolosia.keel.api.http

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement

/**
 * 已建立的双向 WebSocket。
 *
 * 帧格式固定为 `{"event": "<name>", "data": {...}}`，收发同构；
 * [flow] 在连接关闭时结束，[send] 只入队不等待网络写出。
 */
interface WebSocketConnection {

    /** 两步握手第一段拿到的远端会话 id；[WebSocketRequest] 直连时为 null。 */
    val id: String?

    /** 下行事件流。 */
    val flow: Flow<WsEvent>

    /** 发送一个事件；连接已关闭时忽略。 */
    fun send(event: String, data: JsonElement? = null)

    /** 主动关闭；可重复调用。 */
    fun close()

    /** 等待下行流结束。 */
    suspend fun await()
}
