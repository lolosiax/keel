package moe.lolosia.keel.plugins.image.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/** 原始像素的区间读取；`length < 0` 表示读到结尾。 */
@PublicApi
@Serializable
data class ImagePixelReadRequest(
    val id: ImageId,
    val offset: Long = 0,
    val length: Long = -1,
)
