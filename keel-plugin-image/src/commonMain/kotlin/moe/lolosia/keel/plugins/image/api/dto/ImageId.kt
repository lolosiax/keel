package moe.lolosia.keel.plugins.image.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/**
 * 图片的内容地址。
 *
 * [hash] 是原始编码字节的 SHA-256 十六进制；[format] 是 MIME（`image/png` 等）。
 * 只用值类型传参，不依赖 `keel-image` 的 `ImageFormat`，消费方不会因此链入 codec。
 */
@PublicApi
@Serializable
data class ImageId(
    val hash: String,
    val format: String,
)
