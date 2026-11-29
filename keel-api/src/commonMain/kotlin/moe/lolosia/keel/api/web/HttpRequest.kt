package moe.lolosia.keel.api.web

import kotlinx.serialization.Serializable

/**
 * 一次请求的只读快照，由 Host 从 Ktor 的 `ApplicationCall` 提取后传入插件。
 *
 * 不能在插件里拿到 `ApplicationCall`：它绑定 Host 的协程作用域与线程，
 * 跨运行时使用会直接崩。
 */
@Serializable
data class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, List<String>> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
    /**
     * 大请求体：为 true 时 [body] 为空，改用 `ctx.bodyStream()` 经 Host 分块读取。
     *
     * Host 不等请求体收完就分发；客户端一边上传，插件一边拉取，
     * 中间只有 Host 侧有界队列缓冲，整包不会复制进事件载荷。
     */
    val streaming: Boolean = false,
    /** 流式请求体的读取句柄；[streaming] 为 false 时为空。只能读一次。 */
    val bodyStreamId: String? = null,
    /** 请求体总字节数；未知时为 -1。 */
    val bodyLength: Long = -1,
    val remoteAddress: String? = null,
    val traceId: String? = null,
)
