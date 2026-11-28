package moe.lolosia.keel.host.res

import moe.lolosia.keel.api.res.ResourcePolicy
import moe.lolosia.keel.api.res.ResourceResolver

/** 一次资源请求命中的挂载点。 */
internal class ResourceMatch(
    val pluginId: ULong?,
    val prefix: String,
    val name: String,
    val resolver: ResourceResolver,
    val policy: ResourcePolicy,
)
