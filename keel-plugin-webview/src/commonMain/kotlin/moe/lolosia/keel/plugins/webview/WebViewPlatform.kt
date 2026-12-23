package moe.lolosia.keel.plugins.webview

/** 启动原生 WebView2 外壳所需的参数。 */
internal class WebViewStartConfig(
    val nativeDir: String,
    val dataDir: String,
    val title: String,
    val enableDevtools: Boolean,
)

/**
 * 平台侧（目前只有 mingwX64）WebView2 外壳适配。
 */
internal expect object WebViewPlatform {

    /** 把壳与各插件 `ui/` 资源作为内存表交给外壳；不落盘。 */
    fun setResources(nativeDir: String, resources: Map<String, ByteArray>)

    fun start(config: WebViewStartConfig): Int

    fun stop(): Int

    fun show(): Int

    fun isRunning(): Boolean

    fun send(text: String): Int

    fun lastError(): String
}
