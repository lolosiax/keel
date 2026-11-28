package moe.lolosia.keel.api.host

import kotlinx.serialization.Serializable

/**
 * 流式请求体的一块内容。
 *
 * [eof] 为 true 时表示请求体已经读完，[bytes] 可能为空。
 */
@Serializable
data class HttpBodyReply(
    val bytes: ByteArray = ByteArray(0),
    val eof: Boolean = false,
)
