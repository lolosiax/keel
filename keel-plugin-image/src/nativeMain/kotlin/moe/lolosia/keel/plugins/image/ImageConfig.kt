package moe.lolosia.keel.plugins.image

import kotlinx.serialization.Serializable

/** 图片服务配置（`config/plugins/image.yaml`）；缺省值即可直接运行。 */
@Serializable
data class ImageConfig(
    val maxInputBytes: Long = 64L * 1024 * 1024,
    val maxPixels: Long = 32_000_000L,
    val maxDimension: Int = 16384,
    val decodedCacheBytes: Long = 64L * 1024 * 1024,
    val pixelsChunkBytes: Int = 256 * 1024,
    val decodeConcurrency: Int = 2,
    /** HTTP 缩略图允许的最大长边。 */
    val maxThumbEdge: Int = 4096,
    /** EXIF 没有写时区时，折算拍摄时间用的兜底偏移（分钟）；null 表示不折算。 */
    val defaultTimezoneOffsetMinutes: Int? = null,
)
