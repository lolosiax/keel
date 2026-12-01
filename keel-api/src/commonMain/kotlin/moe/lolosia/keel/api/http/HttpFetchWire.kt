package moe.lolosia.keel.api.http

import kotlinx.serialization.Serializable

/**
 * 请求体的一段。
 *
 * [uploadId] 为空时该段是字面量 [bytes]；非空时内容由 Host 反向拉取，
 * 插件用 [HttpUploadPushRequest] 逐块推送，Host 写完一块再回执（背压）。
 */
@Serializable
data class HttpBodySegment(
    val uploadId: String = "",
    val bytes: ByteArray = ByteArray(0),
    /** 流式段的总字节数；未知为 -1，此时整个请求按 chunked 发送。 */
    val size: Long = -1,
)

/**
 * 插件 → Host：打开一次出站请求。
 *
 * Host 立即返回 [HttpFetchOpenReply] 的 streamId，真正的连接在 Host 的协程里建立；
 * 状态码 / 响应头随第一次 [HttpFetchPullReply.head] 返回。
 */
@Serializable
data class HttpFetchRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val bodySegments: List<HttpBodySegment> = emptyList(),
    /** 调用方未在 [headers] 里给 `Content-Type` 时使用的值。 */
    val contentType: String? = null,
    val timeoutMillis: Long = 30_000,
    val maxBytes: Long = 32L * 1024 * 1024,
    val followRedirects: Boolean = true,
)

/** Host → 插件：出站请求已登记，后续用 [streamId] 拉取。 */
@Serializable
data class HttpFetchOpenReply(val streamId: String)

/** 插件 → Host：拉取下一块；Host 在无数据时最长等待后回 `pending`。 */
@Serializable
data class HttpFetchPullRequest(val streamId: String)

/**
 * Host → 插件：一次拉取的结果。
 *
 * [head] 为 true 时带回状态码与响应头；[body] 为空不代表结束，
 * 只有 [eof] 才表示响应体读取完毕。
 */
@Serializable
data class HttpFetchPullReply(
    val status: Int = 0,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
    val head: Boolean = false,
    val eof: Boolean = false,
    val pending: Boolean = false,
    val truncated: Boolean = false,
    val error: Boolean = false,
    val message: String = "",
)

/** 插件 → Host：取消并释放一个出站请求。 */
@Serializable
data class HttpFetchCloseRequest(val streamId: String)

/**
 * 插件 → Host：推送一块上行内容。
 *
 * Host 把这一块写进连接之后才回 COMPLETE，因此插件不会跑到连接前面；
 * [eof] 为 true 表示该段结束（[bytes] 为空）；[error] 非空表示生产者失败，
 * Host 中止请求并把消息交给调用方。
 */
@Serializable
data class HttpUploadPushRequest(
    val uploadId: String,
    val bytes: ByteArray = ByteArray(0),
    val eof: Boolean = false,
    val error: String = "",
)
