package moe.lolosia.keel.host.res

import moe.lolosia.keel.abi.c.KEEL_OK
import moe.lolosia.keel.abi.c.KEEL_SUBJECT_RESOURCE_RESOLVE
import moe.lolosia.keel.api.res.Resource
import moe.lolosia.keel.api.res.ResourceMeta
import moe.lolosia.keel.api.res.ResourceResolveRequest
import moe.lolosia.keel.api.res.ResourceResolver
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.host.plugin.HostPump

/**
 * 编程式挂载的 Host 侧代理：Host 只持有 `(pluginId, mountId)`，
 * 元数据与内容都经事件泵向插件请求。
 */
internal class RemoteResourceResolver(
    private val pluginId: ULong,
    private val mountId: String,
) : ResourceResolver {

    override suspend fun resolve(name: String): Resource? {
        val request = ResourceResolveRequest(mountId, name)
        val reply = HostPump.request(
            pluginId,
            KEEL_SUBJECT_RESOURCE_RESOLVE.toULong(),
            ServiceWire.encode(ResourceResolveRequest.serializer(), request),
            RESOLVE_TIMEOUT_MS,
        ) ?: error("插件资源解析超时：$name")
        if (reply.status != KEEL_OK.toInt()) {
            error("插件资源解析失败：status=${reply.status}")
        }
        val meta = ServiceWire.decode(
            ResourceMeta.serializer(),
            reply.payload ?: ByteArray(0),
        )
        if (!meta.found) return null
        return RemoteResource(pluginId, mountId, name, meta)
    }
}
