package moe.lolosia.keel.api.res

import kotlinx.serialization.Serializable

/** 插件上报的一个挂载点。 */
@Serializable
data class ResourceMountRegistration(
    val mountId: String,
    val prefix: String,
    val policy: ResourcePolicy = ResourcePolicy(),
)
