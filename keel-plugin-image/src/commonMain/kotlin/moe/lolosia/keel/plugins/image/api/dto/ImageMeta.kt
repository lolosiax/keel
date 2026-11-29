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
    /** IFD0 DateTime 原文（`yyyy:MM:dd HH:mm:ss`）。 */
    val dateTime: String? = null,
    val lens: String? = null,
    /** F 数，如 1.8。 */
    val aperture: Double? = null,
    /** 曝光时间原文，如 `1/250`。 */
    val exposureTime: String? = null,
    val iso: Int? = null,
    /** 焦距，毫米。 */
    val focalLengthMm: Double? = null,
    /** 归一化后的拍摄墙上时间（`yyyy-MM-dd HH:mm:ss`，不折算时区）。 */
    val takenAtLocal: String? = null,
    /** 折算成 UTC 的拍摄时间；EXIF 没写时区且没有兜底偏移时为 null。 */
    val takenAtEpochMillis: Long? = null,
    /** EXIF 时区偏移（分钟）；缺失为 null。 */
    val takenAtOffsetMinutes: Int? = null,
    /** EXIF 自报的像素尺寸，用于解不了码的格式。 */
    val pixelWidth: Int? = null,
    val pixelHeight: Int? = null,
    val gpsLatitude: Double? = null,
    val gpsLongitude: Double? = null,
    /** 海拔，米；海平面以下为负。 */
    val gpsAltitudeMeters: Double? = null,
)
