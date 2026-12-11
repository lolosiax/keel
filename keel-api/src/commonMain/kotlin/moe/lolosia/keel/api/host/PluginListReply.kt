package moe.lolosia.keel.api.host

import kotlinx.serialization.Serializable

/**
 * 已加载插件的一条只读视图。
 *
 * 用于 `server.plugins`（[PluginRegistry]）的查询应答；只包含跨插件协作需要的字段，
 * 加载 / 启用 / 禁用仍由 Host 的运维接口负责。
 */
@Serializable
data class PluginListEntry(
    val id: String,
    val name: String = "",
    val version: String = "",
    val enabled: Boolean = true,
    val provides: List<String> = emptyList(),
    val requires: List<String> = emptyList(),
)

/** `HostSubjects.PLUGIN_LIST` 的应答载荷。 */
@Serializable
data class PluginListReply(
    val plugins: List<PluginListEntry> = emptyList(),
)
