package moe.lolosia.keel.ui

/**
 * 插件侧的 UI API 注册表与请求分发器。
 *
 * 业务插件把生成的 `UiApiDispatcher` 注册进来；后续 `keel-plugin-webview` 收到页面请求后，
 * 会在这里按 `apiId` 找分发器执行。也可以直接用 [LocalUiTransport] 做无 WebView 的自检。
 */
class UiRpcRouter(val pluginId: String) {

    private val handlers = LinkedHashMap<String, UiApiHandler>()

    /** 注册一个生成的分发器；同 apiId 重复注册以后者为准。 */
    fun register(handler: UiApiHandler) {
        handlers[handler.apiId] = handler
    }

    fun unregister(apiId: String) {
        handlers.remove(apiId)
    }

    fun apiIds(): List<String> = handlers.keys.toList()

    /** 处理一帧已经解码的请求，返回应答；业务异常统一包成 [UiCallReply] 错误信封。 */
    suspend fun handle(request: UiCallRequest): UiCallReply = try {
        if (request.pluginId.isNotBlank() && request.pluginId != pluginId) {
            throw UiRemoteException(404, "插件不存在：${request.pluginId}")
        }
        val handler = handlers[request.apiId]
            ?: throw UiRemoteException(404, "未注册的 UI API：${request.apiId}")
        val result = handler.dispatch(request.method, request.args)
        UiCallReply(callId = request.callId, ok = true, result = result)
    } catch (e: UiRemoteException) {
        UiCallReply(
            callId = request.callId,
            ok = false,
            error = UiError(e.code, e.message ?: "UI RPC 调用失败"),
        )
    } catch (e: Throwable) {
        UiCallReply(
            callId = request.callId,
            ok = false,
            error = UiError(500, e.message ?: e::class.simpleName ?: "插件执行失败"),
        )
    }

    /** 处理一帧编码后的请求字节；协议损坏时返回对应 callId 的错误信封。 */
    suspend fun handleBytes(payload: ByteArray): ByteArray {
        val request = try {
            UiWire.decodeRequest(payload)
        } catch (e: Throwable) {
            return UiWire.encodeReply(
                UiCallReply(
                    callId = "",
                    ok = false,
                    error = UiError(400, "UI RPC 请求解码失败：${e.message}"),
                ),
            )
        }
        return UiWire.encodeReply(handle(request))
    }
}

/**
 * 本地直连传输：请求不经过 WebView 管道，直接在当前运行时里交给 [UiRpcRouter]。
 *
 * 用于插件启动自检、单元测试与后续浏览器 Mock 之外的原生调试。
 */
class LocalUiTransport(private val router: UiRpcRouter) : UiTransport {

    override suspend fun request(payload: ByteArray): ByteArray = router.handleBytes(payload)
}
