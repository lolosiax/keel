package moe.lolosia.keel.api.res

import kotlinx.serialization.Serializable

/** 客户端断开 / 写出结束：取消插件侧 Flow。 */
@Serializable
data class ResourceCloseRequest(
    val sessionId: String,
)
