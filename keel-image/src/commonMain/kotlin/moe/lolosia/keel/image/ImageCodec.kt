package moe.lolosia.keel.image

/**
 * 探测、解码、编码入口。
 *
 * 具体实现由 [ImageCodecs] 注册表分派：内置 PNG / JPEG / WebP / GIF，
 * 第三方可以注册自己的 [ImageCodecProvider]。
 *
 * 同步 API：解码是 CPU 密集操作，由调用方决定放在哪个 dispatcher。
 * 公开面只有 Kotlin 类型；cinterop / 指针不出现在签名里。
 */
object ImageCodec {

    /**
     * 只读头部，不分配像素。
     *
     * [defaultOffsetMinutes] 用于 EXIF 没写时区时的拍摄时间折算；null 表示不折算。
     */
    fun probe(bytes: ByteArray, defaultOffsetMinutes: Int? = null): ImageInfo =
        inspect(bytes, defaultOffsetMinutes).info

    /**
     * 全尺寸解码；源像素超过 [DecodeLimits.maxPixels] 时抛 [ImageTooLargeException]。
     * 像素已按 EXIF orientation 摆正。
     */
    fun decode(bytes: ByteArray, limits: DecodeLimits = DecodeLimits.Default): ImageData {
        val (provider, info) = inspect(bytes)
        checkLimits(info, limits, full = true)
        val decoded = call(provider, "decode") { provider.decode(bytes, limits) }
        return applyOrientation(decoded, info.exif?.orientation ?: 1)
    }

    /**
     * 解码时直接缩放到最长边不超过 [maxEdge]。
     *
     * provider 不支持 scaled decode 时回退到完整解码 + [ImageOps.thumbnail]，
     * 此时源像素数超过 `limits.maxPixels` 会拒绝执行（见 doc/image-design.md §9）。
     */
    fun decodeScaled(
        bytes: ByteArray,
        maxEdge: Int,
        limits: DecodeLimits = DecodeLimits.Default,
    ): ImageData {
        require(maxEdge > 0) { "maxEdge must be positive: $maxEdge" }
        val (provider, info) = inspect(bytes)
        checkLimits(info, limits, full = false)
        val decoded = call(provider, "decodeScaled") {
            provider.decodeScaled(bytes, maxEdge, limits) ?: run {
                val pixels = info.width.toLong() * info.height
                if (pixels > limits.maxPixels) {
                    throw ImageTooLargeException(
                        "${info.format} scaled decode still needs a full decode " +
                            "(${info.width}x${info.height} = $pixels px > maxPixels=${limits.maxPixels})"
                    )
                }
                provider.decode(bytes, limits)
            }
        }
        val oriented = applyOrientation(decoded, info.exif?.orientation ?: 1)
        return ImageOps.thumbnail(oriented, maxEdge)
    }

    /**
     * 编码成目标格式；[quality] 只对 JPEG / WebP 有意义（1–100）。
     *
     * 编码默认丢弃元数据；JPEG 无 alpha，编码时在白底上合成；GIF 只解不编。
     */
    fun encode(image: ImageData, format: ImageFormat, quality: Int = 90): ByteArray {
        require(quality in 1..100) { "quality must be in 1..100: $quality" }
        val provider = ImageCodecs.resolve(format)
            ?: throw ImageException("no codec registered for format $format")
        return call(provider, "encode") {
            provider.encode(image, format, quality)
                ?: throw ImageException("$format encoding is not supported")
        }
    }

    private data class Resolved(val provider: ImageCodecProvider, val info: ImageInfo)

    private fun inspect(bytes: ByteArray, defaultOffsetMinutes: Int? = null): Resolved {
        if (bytes.isEmpty()) throw ImageException("empty image data")
        for (provider in ImageCodecs.providers()) {
            val info = call(provider, "probe") { provider.probe(bytes) } ?: continue
            val exif = info.exif ?: parseExif(bytes, info.format, defaultOffsetMinutes)
            return Resolved(
                provider = provider,
                info = info.copy(
                    exif = exif,
                    frameCount = if (info.animated) 0 else info.frameCount.coerceAtLeast(1),
                ),
            )
        }
        throw ImageException("unrecognized image format")
    }

    /**
     * 隔离第三方实现的异常：内置 codec 的 [ImageException] 原样透出，
     * 其他异常统一包成带 provider id 的 [ImageException]。
     */
    private fun <T> call(provider: ImageCodecProvider, action: String, block: () -> T): T =
        try {
            block()
        } catch (e: ImageException) {
            throw e
        } catch (e: Throwable) {
            throw ImageException("codec '${provider.id}' $action failed: ${e.message}", e)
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
