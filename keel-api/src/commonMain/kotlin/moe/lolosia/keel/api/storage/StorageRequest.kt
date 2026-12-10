package moe.lolosia.keel.api.storage

import kotlinx.serialization.Serializable

/**
 * 存储请求载荷（`HostSubjects.STORAGE`）。
 *
 * 线格式见 [StorageWire]：`op` / `path` 进 CBOR 头，[data] 走原始字节段（上限 8 MB）。
 *
 * @property op 读 / 写 / 删
 * @property path 相对插件命名空间的路径
 * @property data 写入时的内容；读 / 删为空
 */
data class StorageRequest(
    val op: StorageOp,
    val path: String,
    val data: ByteArray? = null,
)

/** [StorageRequest] 的控制字段；写入内容走原始字节段。 */
@Serializable
internal data class StorageRequestMeta(
    val op: StorageOp,
    val path: String,
)
