package moe.lolosia.keel.api.res

import kotlinx.serialization.Serializable

/** 插件启用时一次性上报的挂载表；空表也要发，用于清掉上一轮的旧挂载。 */
@Serializable
data class ResourceRegistration(
    val mounts: List<ResourceMountRegistration> = emptyList(),
)
