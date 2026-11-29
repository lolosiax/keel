package moe.lolosia.keel.plugins.image.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/** `ImageSource.open` 的区间请求；`length < 0` 表示读到结尾。 */
@PublicApi
@Serializable
data class ImageReadRequest(
    val offset: Long = 0,
    val length: Long = -1,
)
