package moe.lolosia.keel.plugins.image.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/** 一个 codec 实现负责的格式；`formats` 是 MIME 列表。 */
@PublicApi
@Serializable
data class ImageCodecInfo(
    val id: String,
    val formats: List<String>,
    val canEncode: Boolean = false,
)
