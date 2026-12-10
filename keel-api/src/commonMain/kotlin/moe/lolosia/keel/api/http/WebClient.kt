package moe.lolosia.keel.api.http

/**
 * 插件可用的出站客户端。
 *
 * 低级入口是 [request]：响应头立即返回，响应体是 `Flow<ByteArray>`，
 * 天然支持背压与非阻塞；高级入口见同包的 `get` / `post` / `eventSource` / `ws` 扩展。
 *
 * 所有请求由 Host 代发：插件不直接持有 Ktor / libcurl / WinHTTP。
 */
interface WebClient {

    /**
     * 发起一次请求。
     *
     * 只允许 `http` / `https`；传输层失败抛
     * [moe.lolosia.keel.api.web.ApiException]，业务状态码原样放在 [WebResponse.status]。
     */
    suspend fun request(request: WebRequest): WebResponse

    /**
     * 建立出站 WebSocket。
     *
     * [WebSocketRequest.url] 使用 `ws` / `wss`；连接建立失败抛
     * [moe.lolosia.keel.api.web.ApiException]。
     */
    suspend fun openWebSocket(request: WebSocketRequest): WebSocketConnection
}
