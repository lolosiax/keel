package moe.lolosia.keel.image

// 内置 codec：每格式一个 provider，按 PNG / JPEG / WEBP / GIF 的顺序注册。
// 内置实际解码仍在 nativeInteropMain / GIF 纯 Kotlin 实现里，这里只做适配。

internal object PngCodec : ImageCodecProvider {
    override val id = "png"
    override val formats = listOf(ImageFormat.PNG)

    override fun probe(bytes: ByteArray): ImageInfo? =
        if (sniffFormat(bytes) == ImageFormat.PNG) nativeProbe(bytes, ImageFormat.PNG) else null

    override fun decode(bytes: ByteArray, limits: DecodeLimits): ImageData =
        nativeDecode(bytes, ImageFormat.PNG)

    override fun decodeScaled(bytes: ByteArray, maxEdge: Int, limits: DecodeLimits): ImageData =
        nativeDecodePngScaled(bytes, maxEdge)

    override fun encode(image: ImageData, format: ImageFormat, quality: Int): ByteArray =
        nativeEncodePng(image)
}

internal object JpegCodec : ImageCodecProvider {
    override val id = "jpeg"
    override val formats = listOf(ImageFormat.JPEG)

    override fun probe(bytes: ByteArray): ImageInfo? =
        if (sniffFormat(bytes) == ImageFormat.JPEG) nativeProbe(bytes, ImageFormat.JPEG) else null

    override fun decode(bytes: ByteArray, limits: DecodeLimits): ImageData =
        nativeDecode(bytes, ImageFormat.JPEG)

    override fun decodeScaled(bytes: ByteArray, maxEdge: Int, limits: DecodeLimits): ImageData =
        nativeDecodeJpegScaled(bytes, maxEdge)

    override fun encode(image: ImageData, format: ImageFormat, quality: Int): ByteArray =
        nativeEncodeJpeg(
            width = image.width,
            height = image.height,
            rgb = flattenOnWhite(image),
            quality = quality,
        )
}

internal object WebpCodec : ImageCodecProvider {
    override val id = "webp"
    override val formats = listOf(ImageFormat.WEBP)

    override fun probe(bytes: ByteArray): ImageInfo? {
        if (sniffFormat(bytes) != ImageFormat.WEBP) return null
        val info = nativeProbe(bytes, ImageFormat.WEBP)
        return info.copy(animated = info.animated || isAnimatedWebp(bytes))
    }

    override fun decode(bytes: ByteArray, limits: DecodeLimits): ImageData =
        nativeDecode(bytes, ImageFormat.WEBP)

    override fun decodeScaled(bytes: ByteArray, maxEdge: Int, limits: DecodeLimits): ImageData =
        nativeDecodeWebpScaled(bytes, maxEdge)

    override fun encode(image: ImageData, format: ImageFormat, quality: Int): ByteArray =
        nativeEncodeWebp(image, quality)
}

internal object GifCodec : ImageCodecProvider {
    override val id = "gif"
    override val formats = listOf(ImageFormat.GIF)
    override val canEncode: Boolean = false

    override fun probe(bytes: ByteArray): ImageInfo? = probeGif(bytes)

    override fun decode(bytes: ByteArray, limits: DecodeLimits): ImageData = decodeGif(bytes)

    override fun decodeScaled(bytes: ByteArray, maxEdge: Int, limits: DecodeLimits): ImageData =
        decodeGif(bytes, maxEdge)
}

/** 内置格式的魔数探测；不是内置格式返回 null。 */
internal fun sniffFormat(bytes: ByteArray): ImageFormat? = when {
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

/** 把 RGBA 合成到白底，输出 RGB8（JPEG 没有 alpha）。 */
private fun flattenOnWhite(image: ImageData): ByteArray {
    val src = image.pixels
    val dst = ByteArray(image.width * image.height * 3)
    var source = 0
    var target = 0
    while (source < src.size) {
        val alpha = src[source + 3].toInt() and 0xFF
        if (alpha == 255) {
            dst[target] = src[source]
            dst[target + 1] = src[source + 1]
            dst[target + 2] = src[source + 2]
        } else {
            val inverse = 255 - alpha
            dst[target] = blendOnWhite(src[source], alpha, inverse)
            dst[target + 1] = blendOnWhite(src[source + 1], alpha, inverse)
            dst[target + 2] = blendOnWhite(src[source + 2], alpha, inverse)
        }
        source += 4
        target += 3
    }
    return dst
}

private fun blendOnWhite(channel: Byte, alpha: Int, inverse: Int): Byte =
    (((channel.toInt() and 0xFF) * alpha + 255 * inverse) / 255).toByte()
