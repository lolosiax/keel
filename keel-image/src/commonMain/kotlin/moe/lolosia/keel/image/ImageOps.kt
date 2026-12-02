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
                    // Byte 是无符号分量：必须先 and 0xFF 转成 0..255，否则 >=128 的像素会符号扩展成负数
                    val value =
                        (src[i00 + c].toInt() and 0xFF) * w00 +
                            (src[i10 + c].toInt() and 0xFF) * w10 +
                            (src[i01 + c].toInt() and 0xFF) * w01 +
                            (src[i11 + c].toInt() and 0xFF) * w11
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

    /** 裁剪；越界直接拒绝，不做隐式填充。 */
    fun crop(image: ImageData, x: Int, y: Int, width: Int, height: Int): ImageData {
        require(width > 0 && height > 0) { "crop size must be positive: ${width}x$height" }
        require(x >= 0 && y >= 0 && x + width <= image.width && y + height <= image.height) {
            "crop rect ${width}x$height at ($x,$y) exceeds ${image.width}x${image.height}"
        }
        if (x == 0 && y == 0 && width == image.width && height == image.height) return image

        val src = image.pixels
        val dst = ByteArray(width * height * 4)
        val rowBytes = width * 4
        for (row in 0 until height) {
            val srcOffset = ((y + row) * image.width + x) * 4
            src.copyInto(dst, destinationOffset = row * rowBytes, startIndex = srcOffset, endIndex = srcOffset + rowBytes)
        }
        return ImageData(width, height, dst, image.format)
    }

    /** 顺时针旋转；[degrees] 只接受 90 的整数倍。 */
    fun rotate(image: ImageData, degrees: Int): ImageData {
        val normalized = ((degrees % 360) + 360) % 360
        require(normalized % 90 == 0) { "rotation must be a multiple of 90: $degrees" }
        if (normalized == 0) return image

        val src = image.pixels
        val srcW = image.width
        val srcH = image.height
        if (normalized == 180) {
            val dst = ByteArray(src.size)
            var out = 0
            var i = src.size - 4
            while (i >= 0) {
                dst[out++] = src[i]
                dst[out++] = src[i + 1]
                dst[out++] = src[i + 2]
                dst[out++] = src[i + 3]
                i -= 4
            }
            return ImageData(srcW, srcH, dst, image.format)
        }

        val dstW = srcH
        val dstH = srcW
        val dst = ByteArray(src.size)
        var out = 0
        for (y in 0 until dstH) {
            for (x in 0 until dstW) {
                val sx: Int
                val sy: Int
                if (normalized == 90) {
                    sx = y
                    sy = srcH - 1 - x
                } else {
                    sx = srcW - 1 - y
                    sy = x
                }
                val srcOffset = (sy * srcW + sx) * 4
                dst[out++] = src[srcOffset]
                dst[out++] = src[srcOffset + 1]
                dst[out++] = src[srcOffset + 2]
                dst[out++] = src[srcOffset + 3]
            }
        }
        return ImageData(dstW, dstH, dst, image.format)
    }

    /** 水平 / 垂直镜像。 */
    fun flip(image: ImageData, horizontal: Boolean, vertical: Boolean): ImageData {
        if (!horizontal && !vertical) return image
        val src = image.pixels
        val width = image.width
        val height = image.height
        val dst = ByteArray(src.size)
        for (y in 0 until height) {
            val srcY = if (vertical) height - 1 - y else y
            for (x in 0 until width) {
                val srcX = if (horizontal) width - 1 - x else x
                val srcOffset = (srcY * width + srcX) * 4
                val dstOffset = (y * width + x) * 4
                dst[dstOffset] = src[srcOffset]
                dst[dstOffset + 1] = src[srcOffset + 1]
                dst[dstOffset + 2] = src[srcOffset + 2]
                dst[dstOffset + 3] = src[srcOffset + 3]
            }
        }
        return ImageData(width, height, dst, image.format)
    }
}

/** EXIF orientation 1–8；像素按“显示方向”摆正。 */
internal fun applyOrientation(image: ImageData, orientation: Int): ImageData = when (orientation) {
    2 -> ImageOps.flip(image, horizontal = true, vertical = false)
    3 -> ImageOps.rotate(image, 180)
    4 -> ImageOps.flip(image, horizontal = false, vertical = true)
    5 -> ImageOps.flip(ImageOps.rotate(image, 90), horizontal = true, vertical = false)
    6 -> ImageOps.rotate(image, 90)
    7 -> ImageOps.flip(ImageOps.rotate(image, 270), horizontal = true, vertical = false)
    8 -> ImageOps.rotate(image, 270)
    else -> image
}
