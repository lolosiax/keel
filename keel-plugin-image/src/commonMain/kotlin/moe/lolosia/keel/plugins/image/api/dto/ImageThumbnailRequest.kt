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
    /** 先按归一化矩形裁剪，再缩放；null 表示整图。 */
    val crop: ImageCrop? = null,
    /** `contain`（保持比例放进 maxEdge）或 `cover`（填满后中心裁成 maxEdge 正方形）。 */
    val fit: String = "contain",
)
