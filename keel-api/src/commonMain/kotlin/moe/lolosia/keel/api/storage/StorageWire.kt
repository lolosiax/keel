package moe.lolosia.keel.api.storage

import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.wire.BinaryFrame

/**
 * `HostSubjects.STORAGE` 的线格式。
 *
 * 请求：`op` / `path` 进 CBOR 头，写入内容走原始字节段；
 * 应答：内容走原始字节段，[FLAG_DATA] 表示「对象存在」。
 * 单个对象上限 8 MB，进 CBOR 在 K/N 上只有 ~1 MB/s（见 [BinaryFrame]）。
 */
object StorageWire {

    /** 应答里带内容，即读到的对象存在（空对象也算存在）。 */
    private const val FLAG_DATA: Int = 1

    fun encodeRequest(request: StorageRequest): ByteArray {
        val meta = ServiceWire.encode(
            StorageRequestMeta.serializer(),
            StorageRequestMeta(op = request.op, path = request.path),
        )
        return BinaryFrame.encode(0, meta, request.data ?: ByteArray(0))
    }

    fun decodeRequest(payload: ByteArray): StorageRequest {
        val frame = BinaryFrame.decode(payload)
        val meta = ServiceWire.decode(StorageRequestMeta.serializer(), frame.meta)
        return StorageRequest(op = meta.op, path = meta.path, data = frame.body.takeIf { it.isNotEmpty() })
    }

    fun encodeReply(reply: StorageReply): ByteArray {
        val data = reply.data
        val flags = if (data != null) FLAG_DATA else 0
        return BinaryFrame.encode(flags, body = data ?: ByteArray(0))
    }

    fun decodeReply(payload: ByteArray): StorageReply {
        val frame = BinaryFrame.decode(payload)
        return StorageReply(data = if (frame.flags and FLAG_DATA != 0) frame.body else null)
    }
}
