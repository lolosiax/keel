package moe.lolosia.keel.api.share

import kotlinx.serialization.Serializable

/**
 * 调用方请求拉取共享流的下一块。
 *
 * [maxBytes] 是单次回包的上限建议；owner 会在 1 MiB 硬上限内按它切分。
 */
@Serializable
data class SharedStreamPullRequest(
    val handle: Long,
    val stream: Long,
    val maxBytes: Int,
)
