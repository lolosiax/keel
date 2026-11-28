package moe.lolosia.keel.host.res

import moe.lolosia.keel.api.res.ResourcePolicy
import moe.lolosia.keel.api.res.ResourceResolver

/** 一次请求命中的挂载点；[relative] 已去掉挂载路径。 */
internal class SiteMatch(
    val pluginId: ULong?,
    val pluginName: String?,
    val mountPath: String,
    val relative: String,
    val kind: SiteKind,
    val resolver: ResourceResolver,
    val index: String,
    val spa: Boolean,
    val exclude: List<String>,
    val policy: ResourcePolicy,
)
