package moe.lolosia.keel.api.http

import kotlinx.serialization.Serializable

/**
 * 一次出站 HTTP 请求。
 *
 * @property url 完整 URL；只允许 `http` / `https`
 * @property method HTTP 方法，默认 GET
 * @property headers 请求头；Host 会丢弃 `Host` / `Content-Length` / `Connection`
 * @property body 请求体；文件请用 [HttpBody.Chunks] / [HttpBody.Form]，不要读进内存
 * @property timeoutMillis 连接 + 读取总超时；`0` 表示不限制（SSE / 长连接）
 * @property maxBytes 响应体上限，超出截断并置 `truncated`；`0` 表示不限制
 * @property followRedirects 是否跟随 3xx，最多 5 跳
 */
@Serializable
data class WebRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: HttpBody = HttpBody.Empty,
    val timeoutMillis: Long = 30_000,
    val maxBytes: Long = 32L * 1024 * 1024,
    val followRedirects: Boolean = true,
)
