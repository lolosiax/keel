package moe.lolosia.keel.api.res

import kotlinx.serialization.Serializable

/** 插件上报的一个挂载点；[path] 已由插件侧归一化，相对路径以 `/` 结尾。 */
@Serializable
data class ResourceMountRegistration(
    val mountId: String,
    val path: String,
    val policy: ResourcePolicy = ResourcePolicy(),
)
