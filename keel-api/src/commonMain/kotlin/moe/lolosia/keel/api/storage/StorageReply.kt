package moe.lolosia.keel.api.storage

/**
 * 存储应答（`HostSubjects.STORAGE`）。
 *
 * [data] 只在读操作且对象存在时非空；对象不存在时为 null（与「空对象」区分）。
 * 线格式见 [StorageWire]：内容走原始字节段。
 */
data class StorageReply(val data: ByteArray? = null)
