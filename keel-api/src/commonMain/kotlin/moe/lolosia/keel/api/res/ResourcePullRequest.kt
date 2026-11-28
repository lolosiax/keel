package moe.lolosia.keel.api.res

import kotlinx.serialization.Serializable

/**
 * Host 拉取资源内容。
 *
 * 首次拉取 [sessionId] 为 null，插件据此 resolve + open 并建立会话；
 * 后续只带 [sessionId]，插件继续消费同一个 Flow。
 */
@Serializable
data class ResourcePullRequest(
    val mountId: String,
    val name: String,
    val sessionId: String? = null,
    val offset: Long = 0,
    val length: Long? = null,
)
