package moe.lolosia.keel.host.res

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import moe.lolosia.keel.abi.c.KEEL_OK
import moe.lolosia.keel.abi.c.KEEL_SUBJECT_RESOURCE_CLOSE
import moe.lolosia.keel.abi.c.KEEL_SUBJECT_RESOURCE_PULL
import moe.lolosia.keel.api.res.Resource
import moe.lolosia.keel.api.res.ResourceCloseRequest
import moe.lolosia.keel.api.res.ResourceMeta
import moe.lolosia.keel.api.res.ResourcePullReply
import moe.lolosia.keel.api.res.ResourcePullRequest
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.host.plugin.HostPump

/** 编程式挂载的 Host 侧资源；内容经 `RESOURCE_PULL` 从插件逐块拉取。 */
internal class RemoteResource(
    private val pluginId: ULong,
    private val mountId: String,
    override val name: String,
    private val meta: ResourceMeta,
) : Resource {

    override val size: Long? get() = meta.size

    override val lastModified: Long? get() = meta.lastModified

    override val contentType: String? get() = meta.contentType

    override val etag: String? get() = meta.etag

    override val seekable: Boolean get() = meta.seekable

    override fun open(offset: Long, length: Long?): Flow<ByteArray> = flow {
        var sessionId: String? = null
        try {
            while (true) {
                val request = ResourcePullRequest(
                    mountId = mountId,
                    name = name,
                    sessionId = sessionId,
                    offset = offset,
                    length = length,
                )
                val reply = HostPump.request(
                    pluginId,
                    KEEL_SUBJECT_RESOURCE_PULL.toULong(),
                    ServiceWire.encode(ResourcePullRequest.serializer(), request),
                    PULL_TIMEOUT_MS,
                ) ?: error("插件资源读取超时：$name")
                if (reply.status != KEEL_OK.toInt()) {
                    error("插件资源读取失败：status=${reply.status}")
                }
                val chunk = ServiceWire.decode(
                    ResourcePullReply.serializer(),
                    reply.payload ?: ByteArray(0),
                )
                if (!chunk.found) error("资源不存在：$name")
                chunk.sessionId?.let { sessionId = it }
                if (chunk.bytes.isNotEmpty()) emit(chunk.bytes)
                if (chunk.eof) break
                // pending：插件暂时没有数据，继续拉
            }
        } finally {
            val id = sessionId
            if (id != null) {
                withContext(NonCancellable) {
                    runCatching {
                        HostPump.request(
                            pluginId,
                            KEEL_SUBJECT_RESOURCE_CLOSE.toULong(),
                            ServiceWire.encode(
                                ResourceCloseRequest.serializer(),
                                ResourceCloseRequest(id),
                            ),
                            CLOSE_TIMEOUT_MS,
                        )
                    }
                }
            }
        }
    }
}
