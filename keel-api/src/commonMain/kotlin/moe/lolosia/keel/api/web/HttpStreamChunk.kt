package moe.lolosia.keel.api.web

import kotlinx.serialization.Serializable

/**
 * 流式响应的一块内容。
 *
 * - [pending] 为 true 表示当前没有新数据（例如 SSE 空闲），Host 应继续拉取；
 * - [eof] 为 true 表示流已结束，[bytes] 可能为空。
 */
@Serializable
data class HttpStreamChunk(
    val bytes: ByteArray = ByteArray(0),
    val eof: Boolean = false,
    val pending: Boolean = false,
)
