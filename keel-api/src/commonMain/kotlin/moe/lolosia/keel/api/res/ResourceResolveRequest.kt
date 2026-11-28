package moe.lolosia.keel.api.res

import kotlinx.serialization.Serializable

/** Host 请求解析一个逻辑路径。 */
@Serializable
data class ResourceResolveRequest(
    val mountId: String,
    val name: String,
)
