package moe.lolosia.keel.plugins.webview

import kotlin.concurrent.Volatile
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.Plugin
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.annotation.KeelPluginMain
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.messaging.Message
import moe.lolosia.keel.api.onWorker
import moe.lolosia.keel.api.ui.HostUiTransport
import moe.lolosia.keel.api.ui.UiPagesReply
import moe.lolosia.keel.ui.UiBase64
import moe.lolosia.keel.ui.UiCallReply
import moe.lolosia.keel.ui.UiError
import moe.lolosia.keel.ui.UiWebViewCodec
import moe.lolosia.keel.ui.UiWire

/**
 * 通用 WebView2 壳插件。
 *
 * - `onEnable` 物化壳页面与各插件 `ui/` 资源，打开唯一窗口；
 * - 壳页面加载完成后上报 `shell.ready`，插件回复 Host 聚合后的 `UiPage` 列表；
 * - 页面发出的 `rpc` 外层信封经 `HostUiTransport` 走 Host `UI_CALL` 到目标插件，
 *   目标插件回包再原样封装成 `reply` 投回 WebView2。
 */
@KeelPluginMain
class WebViewPlugin : Plugin {

    private var context: PluginContext? = null
    private var closeWatcher: Job? = null
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile
    private var exitRequested = false

    override fun onLoad(context: PluginContext) {
        this.context = context
        WebViewBridge.attach(context.server.messenger, context.metadata.id)
    }

    override fun onEnable() {
        val context = this.context ?: return
        context.scope.launch {
            runCatching { startShell(context) }
                .onFailure { Log.error("WebView 启动失败：${it.message}", tag = "WebView", cause = it) }
        }
    }

    private suspend fun startShell(context: PluginContext) {
        // 只有 Windows 需要从磁盘加载的 DLL 才物化；壳 / 页面资源常驻内存，不落盘。
        val nativeDir = context.onWorker { context.materialize("native") }
        val pages = context.ui.pages()
        val resources = context.onWorker {
            val loaded = LinkedHashMap<String, ByteArray>()
            val shellClasspath = context.classpath
            shellClasspath.list("shell").forEach { entry ->
                val relative = entry.removePrefix("shell/")
                if (relative.isEmpty() || relative.endsWith("/")) return@forEach
                shellClasspath.read(entry)?.let { loaded["shell/$relative"] = it }
            }
            pages.map { it.pluginId }.distinct().forEach { pluginId ->
                val classpath = context.classpath.of(pluginId)
                classpath.list("ui").forEach { entry ->
                    val relative = entry.removePrefix("ui/")
                    if (relative.isEmpty() || relative.endsWith("/")) return@forEach
                    classpath.read(entry)?.let { loaded["ui/$pluginId/$relative"] = it }
                }
            }
            loaded
        }

        WebViewPlatform.setResources(nativeDir, resources)
        val code = WebViewPlatform.start(
            WebViewStartConfig(
                nativeDir = nativeDir,
                dataDir = context.dataDir,
                title = "Keel UI",
                enableDevtools = true,
            ),
        )
        if (code != 0) {
            error("WebView2 启动失败 code=$code message=${WebViewPlatform.lastError()}")
        }
        Log.info(
            "WebView 窗口已启动：pages=${pages.joinToString { "${it.pluginId}/${it.page.id}" }}" +
                " resources=${resources.size}（内存）",
            tag = "WebView",
        )
        startCloseWatcher(context)
    }

    /** 用户点窗口关闭按钮时仅销毁了 WebView 窗口，这里轮询到窗口退出后请求 Host 停机。 */
    private fun startCloseWatcher(context: PluginContext) {
        closeWatcher?.cancel()
        closeWatcher = context.scope.launch(context.dispatchers.worker) {
            while (isActive) {
                delay(300)
                if (!WebViewPlatform.isRunning()) {
                    Log.info("WebView 窗口已关闭，通知 Host 退出", tag = "WebView")
                    requestHostExit(context)
                    break
                }
            }
        }
    }

    private fun requestHostExit(context: PluginContext) {
        if (exitRequested) return
        exitRequested = true
        Log.info("正在请求 Host 退出", tag = "WebView")
        context.host.post(HostSubjects.CONSOLE_INPUT, "stop".encodeToByteArray())
    }

    override fun onMessage(message: Message): ByteArray? {
        if (message.channel != WebViewBridge.CHANNEL_UI) return null
        val text = message.payload.decodeToString()
        val context = this.context ?: return ByteArray(0)
        context.scope.launch {
            runCatching { handleOuterMessage(context, text) }
                .onFailure { Log.warn("WebView 消息处理失败：${it.message}", tag = "WebView") }
        }
        return ByteArray(0)
    }

    private suspend fun handleOuterMessage(context: PluginContext, text: String) {
        val envelope = UiWebViewCodec.decode(text) ?: run {
            Log.warn("WebView 外层信封解析失败", tag = "WebView")
            return
        }
        when (envelope.type) {
            "shell.ready" -> {
                val pages = context.ui.pages()
                val payload = json.encodeToString(UiPagesReply.serializer(), UiPagesReply(pages))
                send(UiWebViewCodec.encode(UiWebViewCodec.shellPages(payload.encodeToByteArray())))
                Log.info("WebView 壳已就绪，返回 ${pages.size} 个页面", tag = "WebView")
            }

            "rpc" -> handleRpc(context, envelope.id, envelope.payload)

            "shell.exit" -> requestHostExit(context)

            else -> Log.warn("未知的 WebView 外层消息：${envelope.type}", tag = "WebView")
        }
    }

    private suspend fun handleRpc(context: PluginContext, id: Long, payloadBase64: String) {
        val requestBytes = runCatching { UiBase64.decode(payloadBase64) }.getOrElse { error ->
            Log.warn("WebView RPC payload base64 解码失败：${error.message}", tag = "WebView")
            return
        }
        val replyBytes = try {
            HostUiTransport(context.host).request(requestBytes)
        } catch (t: Throwable) {
            val callId = runCatching { UiWire.decodeRequest(requestBytes).callId }.getOrDefault("")
            Log.warn("WebView RPC 经 Host 转发失败：${t.message}", tag = "WebView")
            UiWire.encodeReply(
                UiCallReply(
                    callId = callId,
                    ok = false,
                    error = UiError(500, t.message ?: "UI 调用失败"),
                ),
            )
        }
        send(UiWebViewCodec.encode(UiWebViewCodec.reply(id, replyBytes)))
    }

    private fun send(text: String) {
        val code = WebViewPlatform.send(text)
        if (code != 0) {
            Log.warn("WebView 发送失败 code=$code message=${WebViewPlatform.lastError()}", tag = "WebView")
        }
    }

    override fun onDisable() {
        closeWatcher?.cancel()
        closeWatcher = null
        val code = WebViewPlatform.stop()
        Log.info("WebView 插件已停止（stop=$code）", tag = "WebView")
    }
}
