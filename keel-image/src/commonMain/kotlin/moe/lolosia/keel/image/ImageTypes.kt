package moe.lolosia.keel.image

/**
 * 图像格式，用 MIME 标识。
 *
 * 内置 [PNG] / [JPEG] / [WEBP] / [GIF]；第三方 codec 可以注册任意 MIME 的新格式
 * （见 [ImageCodecs]），相同 [mime] 的两个实例相等。
 */
data class ImageFormat(val mime: String) {
    override fun toString(): String = mime

    companion object {
        val PNG = ImageFormat("image/png")
        val JPEG = ImageFormat("image/jpeg")
        val WEBP = ImageFormat("image/webp")
        val GIF = ImageFormat("image/gif")
    }
}

/**
 * RGBA8 像素，行优先、左上原点、无行填充，长度为 `width * height * 4`。
 *
 * 像素由库分配，调用方不要原地修改。
 */
class ImageData(
    val width: Int,
    val height: Int,
    val pixels: ByteArray,
    val format: ImageFormat,
) {
    init {
        require(width > 0) { "width must be positive: $width" }
        require(height > 0) { "height must be positive: $height" }
        require(pixels.size.toLong() == width.toLong() * height * 4) {
            "pixels length ${pixels.size} != width * height * 4 (${width}x$height)"
        }
    }
}

/** 不解码像素就能得到的信息。 */
data class ImageInfo(
    val width: Int,
    val height: Int,
    val format: ImageFormat,
    val animated: Boolean = false,
    /** 静态图 = 1；动画图 = 0（未知，不扫描全部帧）。 */
    val frameCount: Int = 1,
    val exif: ExifInfo? = null,
)

/**
 * 元数据；解码后像素已经按 [orientation] 摆正。
 *
 * 字段对齐后端 media 的 EXIF 口径：可筛选 / 排序的进强类型属性，
 * 长尾标签暂不进入库的公开模型。
 *
 * @property dateTime IFD0 `DateTime` 原文（`yyyy:MM:dd HH:mm:ss`）
 * @property takenAtLocal 归一化后的墙上时间（`yyyy-MM-dd HH:mm:ss`，不折算时区）
 * @property takenAtEpochMillis 折算成 UTC 的毫秒时间戳；没有时区信息时为 null
 * @property takenAtOffsetMinutes EXIF 时区偏移（分钟）；缺失为 null
 */
data class ExifInfo(
    val orientation: Int,
    val make: String? = null,
    val model: String? = null,
    val dateTime: String? = null,
    val lens: String? = null,
    /** F 数，如 1.8。 */
    val aperture: Double? = null,
    /** 曝光时间原文，如 `1/250`。 */
    val exposureTime: String? = null,
    val iso: Int? = null,
    /** 焦距，毫米。 */
    val focalLengthMm: Double? = null,
    val takenAtLocal: String? = null,
    val takenAtEpochMillis: Long? = null,
    val takenAtOffsetMinutes: Int? = null,
    val pixelWidth: Int? = null,
    val pixelHeight: Int? = null,
    val gpsLatitude: Double? = null,
    val gpsLongitude: Double? = null,
    /** 海拔，米；海平面以下为负。 */
    val gpsAltitudeMeters: Double? = null,
)

/** 全尺寸解码的尺寸上限。 */
data class DecodeLimits(
    val maxPixels: Long,
    val maxDimension: Int,
) {
    companion object {
        val Default = DecodeLimits(
            maxPixels = 32_000_000L,
            maxDimension = 16384,
        )
    }
}

open class ImageException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 原图像素数超过 full-decode 上限；可以改用 [ImageCodec.decodeScaled] / [ImageOps.thumbnail]。 */
class ImageTooLargeException(message: String) : ImageException(message)
