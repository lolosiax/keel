package moe.lolosia.keel.plugins.webview

import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.messaging.Message
import moe.lolosia.keel.api.messaging.Messenger
import kotlin.concurrent.Volatile

/**
 * WebView2 UI 线程回调 → 插件 Worker 事件泵的单向投递口。
 *
 * C++ 回调只做线程安全的 `Messenger.post`，所有解析与 Host 往返都在插件协程里完成。
 */
internal object WebViewBridge {

    const val CHANNEL_UI = "webview.ui"

    @Volatile
    private var messenger: Messenger? = null

    @Volatile
    private var selfId: String = "webview"

    fun attach(messenger: Messenger, pluginId: String) {
        this.messenger = messenger
        this.selfId = pluginId
    }

    /** 由 C++ UI 线程调用；把原始外层信封字符串投递给本插件。 */
    fun onRawMessage(text: String) {
        val current = messenger ?: return
        runCatching {
            current.post(
                Message(
                    target = selfId,
                    channel = CHANNEL_UI,
                    payload = text.encodeToByteArray(),
                ),
            )
        }.onFailure {
            runCatching { Log.warn("WebView 消息投递失败：${it.message}", tag = "WebView") }
        }
    }
}
