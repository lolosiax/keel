package moe.lolosia.keel.image

/**
 * 探测、解码、编码入口。
 *
 * 同步 API：解码是 CPU 密集操作，由调用方决定放在哪个 dispatcher。
 * 公开面只有 Kotlin 类型；cinterop / 指针不出现在签名里。
 */
object ImageCodec {

    /** 只读头部，不分配像素。 */
    fun probe(bytes: ByteArray): ImageInfo {
        if (bytes.isEmpty()) throw ImageException("empty image data")
        val format = detectFormat(bytes)
            ?: throw ImageException("unrecognized image format")
        if (format != ImageFormat.PNG && format != ImageFormat.JPEG) {
            throw ImageException("$format is not supported yet")
        }
        return nativeProbe(bytes, format)
    }

    /**
     * 全尺寸解码；源像素超过 [DecodeLimits.maxPixels] 时抛 [ImageTooLargeException]。
     */
    fun decode(bytes: ByteArray, limits: DecodeLimits = DecodeLimits.Default): ImageData {
        val info = probe(bytes)
        checkLimits(info, limits, full = true)
        return nativeDecode(bytes, info.format)
    }

    /**
     * 解码时直接缩放到最长边不超过 [maxEdge]。
     *
     * JPEG 走 DCT scaling，内存与输出尺寸成正比；
     * PNG 目前仍需完整解码后再缩小（见 doc/image-design.md §9），
     * 因此源像素数超过 `limits.maxPixels` 时拒绝执行。
     */
    fun decodeScaled(
        bytes: ByteArray,
        maxEdge: Int,
        limits: DecodeLimits = DecodeLimits.Default,
    ): ImageData {
        require(maxEdge > 0) { "maxEdge must be positive: $maxEdge" }
        val info = probe(bytes)
        checkLimits(info, limits, full = false)
        val decoded = when (info.format) {
            ImageFormat.JPEG -> nativeDecodeJpegScaled(bytes, maxEdge)
            else -> {
                val pixels = info.width.toLong() * info.height
                if (pixels > limits.maxPixels) {
                    throw ImageTooLargeException(
                        "${info.format} scaled decode still needs a full decode " +
                            "(${info.width}x${info.height} = $pixels px > maxPixels=${limits.maxPixels})"
                    )
                }
                nativeDecode(bytes, info.format)
            }
        }
        return ImageOps.thumbnail(decoded, maxEdge)
    }

    private fun checkLimits(info: ImageInfo, limits: DecodeLimits, full: Boolean) {
        if (info.width <= 0 || info.height <= 0) {
            throw ImageException("invalid image size ${info.width}x${info.height}")
        }
        if (info.width > limits.maxDimension || info.height > limits.maxDimension) {
            throw ImageTooLargeException(
                "image ${info.width}x${info.height} exceeds maxDimension=${limits.maxDimension}"
            )
        }
        val pixels = info.width.toLong() * info.height
        if (full && pixels > limits.maxPixels) {
            throw ImageTooLargeException(
                "image ${info.width}x${info.height} = $pixels px exceeds maxPixels=${limits.maxPixels}; " +
                    "use decodeScaled or thumbnail instead"
            )
        }
    }
}

internal fun detectFormat(bytes: ByteArray): ImageFormat? = when {
    bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
        bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() &&
        bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
        bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte() -> ImageFormat.PNG

    bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
        bytes[2] == 0xFF.toByte() -> ImageFormat.JPEG

    bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte() -> ImageFormat.WEBP

    bytes.size >= 6 &&
        bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == '8'.code.toByte() -> ImageFormat.GIF

    else -> null
}
