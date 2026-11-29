package moe.lolosia.keel.plugins.image.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/** 服务侧编码请求：把已存图片转成目标格式。 */
@PublicApi
@Serializable
data class ImageEncodeRequest(
    val id: ImageId,
    val format: String,
    val quality: Int = 90,
)
