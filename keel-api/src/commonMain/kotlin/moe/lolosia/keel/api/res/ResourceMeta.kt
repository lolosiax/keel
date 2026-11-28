package moe.lolosia.keel.api.res

import kotlinx.serialization.Serializable

/** 解析结果；[found] 为 false 时其余字段无意义。 */
@Serializable
data class ResourceMeta(
    val found: Boolean = false,
    val size: Long? = null,
    val lastModified: Long? = null,
    val contentType: String? = null,
    val etag: String? = null,
    val seekable: Boolean = false,
)
