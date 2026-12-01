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
 * 状态码 / 响应头随第一次拉取（`head` 帧）返回。
 *
 * [HttpBodySegment.bytes] 只放小的字面量段（multipart 边界与段头、短文本字段）；
 * 大内容一律走流式段，避免进 CBOR（见 [HttpFrame]）。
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
 * Host → 插件：拉取结果的控制字段；只随 `head` / `error` 帧出现。
 *
 * 响应体字节不进 CBOR，走 [HttpFrame] 的原始字节段。
 */
@Serializable
data class HttpFetchPullMeta(
    val status: Int = 0,
    val headers: Map<String, String> = emptyMap(),
    val message: String = "",
)

/** 插件 → Host：取消并释放一个出站请求。 */
@Serializable
data class HttpFetchCloseRequest(val streamId: String)

/**
 * 插件 → Host：推送一块上行内容的控制字段。
 *
 * 内容本身走 [HttpFrame] 的原始字节段；`eof` 由帧标志表达。
 * [error] 非空表示生产者失败，Host 中止请求并把消息交给调用方。
 */
@Serializable
data class HttpUploadPushMeta(
    val uploadId: String,
    val error: String = "",
)
