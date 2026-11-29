package moe.lolosia.keel.plugins.image.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/** 不解码像素就能得到的信息；值类型，可跨插件传递。 */
@PublicApi
@Serializable
data class ImageMeta(
    val width: Int,
    val height: Int,
    val format: String,
    val animated: Boolean = false,
    /** 静态图 = 1；动画图 = 0（未知，不扫描全部帧）。 */
    val frameCount: Int = 1,
    val orientation: Int = 1,
    val make: String? = null,
    val model: String? = null,
    val dateTime: String? = null,
)
