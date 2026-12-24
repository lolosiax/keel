@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package moe.lolosia.keel.ui

import kotlinx.browser.window
import kotlinx.coroutines.await
import org.khronos.webgl.Int8Array
import org.khronos.webgl.toByteArray

/**
 * Compose wasm 公共字体加载。
 *
 * Compose wasm 没有系统字体管理器，中文不载入字体会画出豆腐块；通用 WebView2 壳
 * （`keel-plugin-webview`）在 `https://keel.local/system-font` 把 Windows 系统中文字体
 * 当普通静态资源发出来。浏览器开发模式下没有这个端点，失败时返回 null，回退默认字体。
 */
object KeelUiFonts {

    const val SYSTEM_FONT_URL: String = "https://keel.local/system-font"

    /**
     * 载入壳提供的系统字体字节。
     *
     * 直接走 fetch → ArrayBuffer → Int8Array，不经过 base64 字符串往返：
     * 系统字体约十几 MB，base64 编解码与跨 wasm 边界复制会带来明显启动延迟。
     *
     * @param query 页面的查询串（如 `?font=simsun`），原样透传给壳，便于切换点阵宋体对比
     */
    suspend fun fetchSystemFont(query: String = ""): ByteArray? = runCatching {
        val url = if (query.startsWith("?")) "$SYSTEM_FONT_URL$query" else SYSTEM_FONT_URL
        val response = window.fetch(url).await()
        if (!response.ok) return@runCatching null
        val bytes = Int8Array(response.arrayBuffer().await()).toByteArray()
        bytes.takeIf { it.isNotEmpty() }
    }.getOrNull()
}
