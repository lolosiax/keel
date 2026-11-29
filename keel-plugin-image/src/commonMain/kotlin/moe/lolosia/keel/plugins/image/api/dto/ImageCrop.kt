package moe.lolosia.keel.plugins.image.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/**
 * 归一化裁剪矩形：所有值都是相对原图宽高的 0..1 比例。
 *
 * 约束：`x + width <= 1`、`y + height <= 1`，且宽高大于 0。
 */
@PublicApi
@Serializable
data class ImageCrop(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
)
