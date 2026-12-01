package moe.lolosia.keel.api.http

import kotlinx.coroutines.flow.Flow

/**
 * 一条已建立的事件流。
 *
 * [flow] 是冷流：每次收集都会从当前读到的位置继续；通常只收集一次。
 * 取消收集或调用 [close] 都会关闭远端连接。
 */
interface SseSession {

    /** 两步握手第一段拿到的远端会话 id；`raw` 直连时为 null。 */
    val id: String?

    val flow: Flow<SseEvent>

    /** 关闭远端连接；可重复调用。 */
    fun close()
}
