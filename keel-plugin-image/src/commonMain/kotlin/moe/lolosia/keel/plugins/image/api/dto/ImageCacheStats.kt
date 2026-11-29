package moe.lolosia.keel.plugins.image.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

@PublicApi
@Serializable
data class ImageCacheStats(
    val originals: Int = 0,
    val originalBytes: Long = 0,
    val decoded: Int = 0,
    val decodedBytes: Long = 0,
    val thumbnails: Int = 0,
    val thumbnailBytes: Long = 0,
    val hits: Long = 0,
    val misses: Long = 0,
)
