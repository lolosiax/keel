@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package moe.lolosia.keel.ui

import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

@JsFun(
    """(url, callback) => {
      fetch(url).then(async (response) => {
        if (!response.ok) { callback(''); return; }
        const bytes = new Uint8Array(await response.arrayBuffer());
        let binary = '';
        const chunk = 0x8000;
        for (let i = 0; i < bytes.length; i += chunk) {
          binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
        }
        callback(btoa(binary));
      }).catch(() => callback(''));
    }"""
)
private external fun fetchFontBase64(url: String, callback: (String) -> Unit)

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
     * @param query 页面的查询串（如 `?font=simsun`），原样透传给壳，便于切换点阵宋体对比
     */
    suspend fun fetchSystemFont(query: String = ""): ByteArray? {
        val url = if (query.startsWith("?")) "$SYSTEM_FONT_URL$query" else SYSTEM_FONT_URL
        return suspendCancellableCoroutine { continuation ->
            fetchFontBase64(url) { base64 ->
                if (continuation.isActive) {
                    val bytes = if (base64.isEmpty()) null else runCatching { UiBase64.decode(base64) }.getOrNull()
                    continuation.resume(bytes?.takeIf { it.isNotEmpty() })
                }
            }
        }
    }
}
