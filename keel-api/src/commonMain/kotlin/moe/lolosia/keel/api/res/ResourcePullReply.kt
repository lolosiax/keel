package moe.lolosia.keel.api.res

import kotlinx.serialization.Serializable

/** 一次拉取的结果；空闲时 [pending] 为 true，Host 会继续拉。 */
@Serializable
data class ResourcePullReply(
    val sessionId: String? = null,
    val bytes: ByteArray = ByteArray(0),
    val eof: Boolean = false,
    val pending: Boolean = false,
    val found: Boolean = true,
)
