package moe.lolosia.keel.api.host

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.wire.BinaryFrame

/**
 * 跨运行时读取 `.keel` 资源的应答（`HostSubjects.CLASSPATH`）。
 *
 * 只填与请求操作对应的字段，其余保持默认值。线格式见 [ClasspathWire]：
 * 条目内容走原始字节段，其余进 CBOR 头。
 *
 * @property bytes [ClasspathOp.READ] 的条目内容；条目不存在时为空
 * @property exists [ClasspathOp.EXISTS] 的结果
 * @property entries [ClasspathOp.LIST] 的条目路径；按 `/` 分隔、已排序
 */
data class ClasspathReply(
    val bytes: ByteArray? = null,
    val exists: Boolean = false,
    val entries: List<String>? = null,
)

/** [ClasspathReply] 的控制字段；条目内容走原始字节段。 */
@Serializable
internal data class ClasspathReplyMeta(
    val exists: Boolean = false,
    val entries: List<String>? = null,
)

/**
 * [ClasspathReply] 的线格式。
 *
 * 条目内容走原始字节段，[FLAG_BYTES] 表示「条目存在」（空文件也算存在）；
 * `exists` / `entries` 进 CBOR 头。条目内容可能很大，进 CBOR 在 K/N 上只有 ~1 MB/s。
 */
object ClasspathWire {

    /** 应答里带内容，即条目存在。 */
    private const val FLAG_BYTES: Int = 1

    fun encode(reply: ClasspathReply): ByteArray {
        val meta = ServiceWire.encode(
            ClasspathReplyMeta.serializer(),
            ClasspathReplyMeta(exists = reply.exists, entries = reply.entries),
        )
        val flags = if (reply.bytes != null) FLAG_BYTES else 0
        return BinaryFrame.encode(flags, meta, reply.bytes ?: ByteArray(0))
    }

    fun decode(payload: ByteArray): ClasspathReply {
        val frame = BinaryFrame.decode(payload)
        val meta = if (frame.meta.isEmpty()) {
            ClasspathReplyMeta()
        } else {
            ServiceWire.decode(ClasspathReplyMeta.serializer(), frame.meta)
        }
        return ClasspathReply(
            bytes = if (frame.flags and FLAG_BYTES != 0) frame.body else null,
            exists = meta.exists,
            entries = meta.entries,
        )
    }
}
