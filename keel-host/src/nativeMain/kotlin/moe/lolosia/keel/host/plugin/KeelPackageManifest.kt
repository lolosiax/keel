package moe.lolosia.keel.host.plugin

import kotlinx.serialization.*
import moe.lolosia.keel.api.*
import moe.lolosia.keel.api.scripts.ScriptMiddlewareSpec

/** `plugin.json.scripts`：插件内嵌脚本的默认装载声明。 */
@Serializable
data class ScriptManifest(
    val runtime: String = "lua",
    val defaults: List<ScriptDefault> = emptyList(),
)

/**
 * 一条默认脚本声明。
 *
 * [entry] 相对插件资源根（如 `lua/audit.lua`）；[autoLoad] 为 false 时只随包分发，
 * 插件可以在运行时自己装载。
 */
@Serializable
data class ScriptDefault(
    val name: String,
    val entry: String,
    val autoLoad: Boolean = true,
    val middleware: ScriptMiddlewareSpec? = null,
)

/**
 * 构建期注入的插件构建信息（`keelPackage` 写入 `plugin.json`）。
 */
@Serializable
data class PluginBuildInfo(
    val gitSha: String = "unknown",
    val commitTime: String = "unknown",
)

/**
 * `.keel` 包根的 `plugin.json`。
 *
 * @property lib 目标名 → 包内动态库相对路径
 * @property resources 资源在包内的前缀，默认 `resources/`
 * @property logTag 日志模块列的显示名；留空时依次回落到 `name`、`id`
 * @property color 插件日志模块名的自定义颜色（`#RRGGBB` / `#RGB`），不填则用哈希色
 * @property buildInfo 构建期注入的 git 提交与提交时间
 * @property kind `native`（默认）或 `capability`
 * @property provides capability 声明的能力名；业务插件的 `requires` 按这里匹配
 * @property schemes capability 支持的 URL scheme（当前用于 database）
 * @property dialect capability 声明的方言 id（`sqlite` / `mariadb`），由 Host 下发给插件
 * @property features capability 声明的能力标签，由 Host 下发给插件
 * @property mounts 声明式站点 / 静态资源挂载；Host 直接解析 classpath / storage / file
 * @property rootRedirect `GET /` 的 302 目标；与其它插件冲突时由 `server.plugin-priority` 仲裁
 * @property scripts 插件内嵌脚本的默认装载声明；null 表示不使用脚本
 * @property http 插件是否需要 HTTP 入口（需要端口 / 对外提供路由或站点）；为 true 时
 *   Host 会绕过 bundle 的关闭 / AUTO 默认值启动 HTTP，并在端口冲突时分配新端口写回配置
 */
@Serializable
data class KeelPackageManifest(
    val id: String,
    val name: String = "",
    val logTag: String? = null,
    val version: String,
    val abiVersion: Int = 1,
    val entry: String,
    val color: String? = null,
    val kind: String = KIND_NATIVE,
    val provides: List<String> = emptyList(),
    val schemes: List<String> = emptyList(),
    val dialect: String? = null,
    val features: List<String> = emptyList(),
    val lib: Map<String, String> = emptyMap(),
    val resources: String = "resources/",
    val requires: List<String> = emptyList(),
    val scripts: ScriptManifest? = null,
    val mounts: List<ResourceMountSpec> = emptyList(),
    val rootRedirect: String? = null,
    val http: Boolean = false,
    val authors: List<String> = emptyList(),
    val sha256: String? = null,
    val buildInfo: PluginBuildInfo? = null,
) {

    val isCapability: Boolean get() = kind == KIND_CAPABILITY

    /** 日志模块列实际显示的名称；`logTag` 优先，其次 `name`，最后 `id`。 */
    val logName: String get() = logTag?.trim()?.takeIf { it.isNotEmpty() } ?: name.ifBlank { id }

    fun libraryFor(target: String): String? = lib[target]

    fun toMetadata(): PluginMetadata = PluginMetadata(
        id = id,
        name = name.ifEmpty { id },
        version = version,
        entry = entry,
        authors = authors,
        color = color,
    )

    companion object {
        const val KIND_NATIVE = "native"
        const val KIND_CAPABILITY = "capability"
    }
}
