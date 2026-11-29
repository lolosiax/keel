package moe.lolosia.keel.api.worker

import kotlinx.coroutines.channels.Channel
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.host.WsSendRequest
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.web.*

/**
 * WebSocket 会话的插件侧上下文。
 *
 * 复用请求上下文的组件表（请求快照、组件挂载、`destroy` 级联），
 * 额外接上入站帧队列与 Host 的发送通道。
 */
internal class WebSocketContextImpl(
    plugin: PluginContext,
    private val wsId: String,
    request: HttpRequest,
    pathParameters: Map<String, String>,
    user: UserSnapshot?,
    private val incoming: Channel<WebSocketFrame?>,
) : RequestContextImpl(plugin, request, pathParameters, user), WebSocketContext {

    override suspend fun request(): HttpRequest = requireWebRequest().request()

    override suspend fun pathParameters(): Map<String, String> = requireWebRequest().pathParameters()

    override suspend fun user(): UserSnapshot? = requireWebRequest().user()

    override suspend fun receive(): WebSocketFrame? = incoming.receiveCatching().getOrNull()

    override suspend fun sendText(text: String) {
        send(WsSendRequest(wsId, WebSocketFrameType.TEXT, text.encodeToByteArray()))
    }

    override suspend fun sendBinary(bytes: ByteArray) {
        send(WsSendRequest(wsId, WebSocketFrameType.BINARY, bytes))
    }

    override suspend fun close(code: Int, reason: String) {
        try {
            send(WsSendRequest(wsId, close = true, code = code, reason = reason))
        } finally {
            incoming.close()
        }
    }

    private suspend fun send(request: WsSendRequest) {
        plugin.host.requestAsync(
            HostSubjects.WS_SEND,
            ServiceWire.encode(WsSendRequest.serializer(), request),
        )
    }
}
