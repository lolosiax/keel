package moe.lolosia.keel.image

import kotlin.math.floor
import kotlin.math.roundToInt

object ImageOps {

    /** 精确尺寸缩放；可能拉伸。采用双线性插值，保留 alpha。 */
    fun resize(image: ImageData, width: Int, height: Int): ImageData {
        require(width > 0) { "width must be positive: $width" }
        require(height > 0) { "height must be positive: $height" }
        if (width == image.width && height == image.height) return image

        val src = image.pixels
        val srcW = image.width
        val srcH = image.height
        val dst = ByteArray(width * height * 4)
        val scaleX = srcW.toDouble() / width
        val scaleY = srcH.toDouble() / height
        var out = 0

        for (y in 0 until height) {
            val fy = (y + 0.5) * scaleY - 0.5
            val y0 = floor(fy).toInt()
            val wy = (fy - y0).coerceIn(0.0, 1.0)
            val row0 = y0.coerceIn(0, srcH - 1) * srcW * 4
            val row1 = (y0 + 1).coerceIn(0, srcH - 1) * srcW * 4

            for (x in 0 until width) {
                val fx = (x + 0.5) * scaleX - 0.5
                val x0 = floor(fx).toInt()
                val wx = (fx - x0).coerceIn(0.0, 1.0)
                val col0 = x0.coerceIn(0, srcW - 1) * 4
                val col1 = (x0 + 1).coerceIn(0, srcW - 1) * 4

                val w00 = (1 - wx) * (1 - wy)
                val w10 = wx * (1 - wy)
                val w01 = (1 - wx) * wy
                val w11 = wx * wy

                val i00 = row0 + col0
                val i10 = row0 + col1
                val i01 = row1 + col0
                val i11 = row1 + col1
                for (c in 0 until 4) {
                    val value =
                        src[i00 + c].toInt() * w00 +
                            src[i10 + c].toInt() * w10 +
                            src[i01 + c].toInt() * w01 +
                            src[i11 + c].toInt() * w11
                    dst[out++] = (value + 0.5).toInt().coerceIn(0, 255).toByte()
                }
            }
        }
        return ImageData(width, height, dst, image.format)
    }

    /** 等比缩放到最长边不超过 [maxEdge]；不放大。 */
    fun thumbnail(image: ImageData, maxEdge: Int): ImageData {
        require(maxEdge > 0) { "maxEdge must be positive: $maxEdge" }
        val longest = maxOf(image.width, image.height)
        if (longest <= maxEdge) return image
        val ratio = maxEdge.toDouble() / longest
        val width = maxOf(1, (image.width * ratio).roundToInt())
        val height = maxOf(1, (image.height * ratio).roundToInt())
        return resize(image, width, height)
    }
}
