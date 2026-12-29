package moe.lolosia.keel.api.worker

import moe.lolosia.keel.api.PluginMetadata
import moe.lolosia.keel.api.PluginRegistry
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.host.PluginListReply
import moe.lolosia.keel.api.service.ServiceWire

/**
 * JVM 调试运行时的 [PluginRegistry]：每次查询都向 Host 反向请求当前插件表。
 *
 * 表很小（演示 / 调试规模），不缓存，避免 Host 侧启停后视图过期。
 */
internal object JvmPluginRegistry : PluginRegistry {

    override val ids: List<String> get() = fetch().mapNotNull { it.id.takeIf(String::isNotBlank) }

    override fun metadata(id: String): PluginMetadata? =
        fetch().firstOrNull { it.id == id }?.let { entry ->
            PluginMetadata(
                id = entry.id,
                name = entry.name,
                version = entry.version,
                entry = "",
            )
        }

    override fun isEnabled(id: String): Boolean =
        fetch().firstOrNull { it.id == id }?.enabled ?: false

    private fun fetch(): List<moe.lolosia.keel.api.host.PluginListEntry> {
        val reply = JvmHostLink.request(HostSubjects.PLUGIN_LIST, ByteArray(0))
        return ServiceWire.decode(PluginListReply.serializer(), reply).plugins
    }
}
