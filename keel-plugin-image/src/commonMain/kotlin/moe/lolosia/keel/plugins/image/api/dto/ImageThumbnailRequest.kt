package moe.lolosia.keel.plugins.image.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/** 服务侧缩略图请求：解码时按 [maxEdge] 缩放，再编码成 [format]。 */
@PublicApi
@Serializable
data class ImageThumbnailRequest(
    val id: ImageId,
    val maxEdge: Int,
    val format: String = "image/webp",
    val quality: Int = 90,
)
