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
)
