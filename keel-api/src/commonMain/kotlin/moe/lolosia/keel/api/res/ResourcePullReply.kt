package moe.lolosia.keel.api.res

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.wire.BinaryFrame

/** 一次拉取的结果；空闲时 [pending] 为 true，Host 会继续拉。 */
data class ResourcePullReply(
    val sessionId: String? = null,
    val bytes: ByteArray = ByteArray(0),
    val eof: Boolean = false,
    val pending: Boolean = false,
    val found: Boolean = true,
)

/** [ResourcePullReply] 的控制字段；内容块走原始字节段，不进 CBOR。 */
@Serializable
internal data class ResourcePullMeta(
    val sessionId: String? = null,
    val found: Boolean = true,
)

/**
 * [ResourcePullReply] 的线格式。
 *
 * `eof` / `pending` 用帧标志表达，`sessionId` / `found` 进 CBOR 头，内容块走原始字节段。
 * 内容块可达 1 MiB，进 CBOR 在 K/N 上只有 ~1 MB/s（见 [BinaryFrame]）。
 */
object ResourcePullWire {

    fun encode(reply: ResourcePullReply): ByteArray {
        var flags = 0
        if (reply.eof) flags = flags or BinaryFrame.FLAG_EOF
        if (reply.pending) flags = flags or BinaryFrame.FLAG_PENDING
        val meta = ServiceWire.encode(
            ResourcePullMeta.serializer(),
            ResourcePullMeta(sessionId = reply.sessionId, found = reply.found),
        )
        return BinaryFrame.encode(flags, meta, reply.bytes)
    }

    fun decode(payload: ByteArray): ResourcePullReply {
        val frame = BinaryFrame.decode(payload)
        val meta = if (frame.meta.isEmpty()) {
            ResourcePullMeta()
        } else {
            ServiceWire.decode(ResourcePullMeta.serializer(), frame.meta)
        }
        return ResourcePullReply(
            sessionId = meta.sessionId,
            bytes = frame.body,
            eof = frame.eof,
            pending = frame.pending,
            found = meta.found,
        )
    }
}
