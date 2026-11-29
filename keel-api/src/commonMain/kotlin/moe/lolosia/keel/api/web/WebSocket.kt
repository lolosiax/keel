package moe.lolosia.keel.api.web

/** WebSocket 数据帧类型；控制帧（ping/pong/close）由 Host 与 Ktor 处理。 */
enum class WebSocketFrameType { TEXT, BINARY }

/** 一个完整的 WebSocket 入站帧；分片已由 Host 重组。 */
data class WebSocketFrame(
    val type: WebSocketFrameType,
    val data: ByteArray,
) {
    /** 文本帧内容；二进制帧按 UTF-8 解码。 */
    val text: String get() = data.decodeToString()
}

/**
 * 一次 WebSocket 会话的插件侧上下文。
 *
 * 由 Host 在握手成功后创建；handler 返回时会话随即关闭。入站帧按到达顺序交付，
 * 消费得慢时 Host 会暂停读取客户端，背压力度由 TCP 窗口与插件收件箱共同决定。
 *
 * 用法：
 * ```
 * context.routes.registerWebSocket("/ws/echo") { ws ->
 *     while (true) {
 *         val frame = ws.receive() ?: break
 *         if (frame.type == WebSocketFrameType.TEXT) ws.sendText(frame.text)
 *     }
 * }
 * ```
 */
interface WebSocketContext : LocalContext {

    /** 握手请求的快照；升级后请求体不再可用。 */
    suspend fun request(): HttpRequest

    suspend fun pathParameters(): Map<String, String>

    /** 握手时的登录用户；未登录返回 null。 */
    suspend fun user(): UserSnapshot?

    /** 下一帧；会话已关闭返回 null。 */
    suspend fun receive(): WebSocketFrame?

    suspend fun sendText(text: String)

    suspend fun sendBinary(bytes: ByteArray)

    /** 发送关闭帧并结束会话；重复调用是空操作。 */
    suspend fun close(code: Int = 1000, reason: String = "")
}
