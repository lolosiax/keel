package moe.lolosia.keel.host.plugin

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.res.ResourceAuth
import moe.lolosia.keel.api.res.ResourcePolicy

/**
 * `plugin.json` 里的一个声明式资源挂载。
 *
 * - `source = classpath`：`.keel` 包内资源，`root` 相对包内 `resources/`；
 * - `source = storage`：插件持久化目录，`root` 相对 `<dataRoot>/data/<id>/`；
 * - `source = file`：磁盘目录，`root` 绝对路径或相对 Host 的 dataRoot。
 *
 * Host 原生解析这三种来源，不经过插件 ABI。
 */
@Serializable
data class ResourceMountSpec(
    val prefix: String = "",
    val source: String = "classpath",
    val root: String = "",
    val auth: ResourceAuth = ResourceAuth.Required,
    val permission: String? = null,
    val cacheControl: String = "no-cache",
) {
    fun toPolicy(): ResourcePolicy = ResourcePolicy(
        auth = auth,
        permission = permission,
        cacheControl = cacheControl,
    )
}
