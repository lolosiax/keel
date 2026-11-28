package moe.lolosia.keel.api.host

import kotlinx.serialization.Serializable

/**
 * 流式请求体的一次分块读取。
 *
 * Host 只按 [streamId] 线性推进游标；同一请求体只能顺序读一次。
 */
@Serializable
data class HttpBodyRequest(
    val streamId: String,
)
