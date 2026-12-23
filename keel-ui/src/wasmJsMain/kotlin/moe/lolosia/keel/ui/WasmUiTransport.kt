@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package moe.lolosia.keel.ui

import kotlinx.coroutines.CompletableDeferred

/** 浏览器与宿主交互的底层函数；由 WebView 壳注入，或运行在 iframe 里时经 parent 转发。 */
@JsFun(
    "() => !!(globalThis.parent && globalThis.parent !== globalThis) || " +
        "!!(globalThis.chrome && globalThis.chrome.webview)"
)
private external fun bridgeAvailable(): Boolean

@JsFun(
    "(message) => {" +
        " if (globalThis.parent && globalThis.parent !== globalThis) {" +
        "   globalThis.parent.postMessage(message, '*');" +
        " } else if (globalThis.chrome && globalThis.chrome.webview) {" +
        "   globalThis.chrome.webview.postMessage(message);" +
        " } else {" +
        "   throw new Error('no ui transport');" +
        " }" +
        "}"
)
private external fun bridgePost(message: String)

@JsFun(
    "(callback) => {" +
        " const onMessage = (event) => {" +
        "   const data = event && event.data !== undefined ? event.data : event;" +
        "   callback(typeof data === 'string' ? data : JSON.stringify(data));" +
        " };" +
        " if (globalThis.parent && globalThis.parent !== globalThis) {" +
        "   globalThis.addEventListener('message', onMessage);" +
        " } else if (globalThis.chrome && globalThis.chrome.webview) {" +
        "   globalThis.chrome.webview.addEventListener('message', onMessage);" +
        " }" +
        "}"
)
private external fun bridgeListen(callback: (String) -> Unit)

/**
 * WebView2 / 浏览器 iframe 上的 UI 传输实现。
 *
 * - iframe 内优先经 `parent.postMessage` 把信封交给壳页面，由壳统一转发到 WebView2；
 * - 顶层页面直接走 `chrome.webview`；
 * - 应答按 `id` 配对回 pending 表，从而在 wasm 协程里模拟一次 `suspend` 调用。
 */
class WasmUiTransport : UiTransport {

    private val pending = mutableMapOf<Long, CompletableDeferred<ByteArray>>()
    private var sequence = 0L
    private var listening = false

    override suspend fun request(payload: ByteArray): ByteArray {
        if (!available()) throw UiTransportUnavailableException()
        ensureListening()
        val id = ++sequence
        val deferred = CompletableDeferred<ByteArray>()
        pending[id] = deferred
        try {
            bridgePost(UiWebViewCodec.encode(UiWebViewCodec.rpc(id, payload)))
            return deferred.await()
        } finally {
            pending.remove(id)
        }
    }

    private fun ensureListening() {
        if (listening) return
        bridgeListen(::onMessage)
        listening = true
    }

    private fun onMessage(text: String) {
        val envelope = UiWebViewCodec.decode(text) ?: return
        if (envelope.keelUi != 1 || envelope.type != "reply") return
        val deferred = pending.remove(envelope.id) ?: return
        val error = envelope.error
        if (!error.isNullOrBlank()) {
            deferred.completeExceptionally(UiException(error))
            return
        }
        val bytes = runCatching { UiBase64.decode(envelope.payload) }.getOrNull()
        if (bytes == null) {
            deferred.completeExceptionally(UiProtocolException("WebView 应答 base64 解码失败"))
        } else {
            deferred.complete(bytes)
        }
    }

    companion object {
        /** 当前页面是否运行在带 WebView 桥的壳里（iframe 或顶层 WebView2）。 */
        fun available(): Boolean = runCatching { bridgeAvailable() }.getOrDefault(false)
    }
}
