package moe.lolosia.keel.host.plugin

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.res.ResourceAuth
import moe.lolosia.keel.api.res.ResourcePolicy

/**
 * `plugin.json` 里的一个声明式挂载点。
 *
 * - `kind = files`：纯静态文件，没有 index、没有 SPA 回退，缺失即 404；
 * - `kind = web`：静态站点，根路径回 [index]；[spa] 为 true 时其余缺失路径也回 index。
 *
 * [path] 是绝对路径（`/hello/`、`/res/hello/private/`），可以有多级；Host 按最长路径
 * 匹配，同路径时由 `application.yaml` 的 `server.plugin-priority` 仲裁。
 *
 * `source` 决定资源来源：
 * - `classpath`：`.keel` 包内资源，[root] 相对包内 `resources/`；
 * - `storage`：插件持久化目录，[root] 相对 `<dataRoot>/data/<id>/`；
 * - `file`：磁盘目录，[root] 为绝对路径或相对 Host 的 dataRoot。
 *
 * Host 原生解析这三种来源，不经过插件 ABI。
 */
@Serializable
data class ResourceMountSpec(
    val path: String = "",
    val kind: String = KIND_FILES,
    val source: String = "classpath",
    val root: String = "",
    val index: String = "index.html",
    val spa: Boolean = false,
    val exclude: List<String> = emptyList(),
    val auth: ResourceAuth = ResourceAuth.None,
    val permission: String? = null,
    val cacheControl: String = "no-cache",
) {
    fun toPolicy(): ResourcePolicy = ResourcePolicy(
        auth = auth,
        permission = permission,
        cacheControl = cacheControl,
    )

    companion object {
        const val KIND_FILES = "files"
        const val KIND_WEB = "web"
    }
}
