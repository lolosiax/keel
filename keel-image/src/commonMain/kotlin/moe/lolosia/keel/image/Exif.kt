package moe.lolosia.keel.image

/**
 * 最小 EXIF 解析：取向、设备、镜头、曝光参数、拍摄时间与 GPS。
 *
 * 不引入 libexif（LGPL）；JPEG 的 APP1、PNG 的 `eXIf`、WebP 的 RIFF `EXIF`
 * 都在 Kotlin 侧按 TIFF 结构读取，任何越界 / 异常结构都按“没有 EXIF”处理。
 *
 * 字段口径与后端 media 对齐：可筛选 / 排序的进强类型属性，长尾标签不进入公开模型。
 */
internal fun parseExif(
    bytes: ByteArray,
    format: ImageFormat,
    defaultOffsetMinutes: Int? = null,
): ExifInfo? {
    val tiff = when (format) {
        ImageFormat.JPEG -> jpegExif(bytes)
        ImageFormat.PNG -> pngExif(bytes)
        ImageFormat.WEBP -> webpExif(bytes)
        else -> null
    } ?: return null
    return try {
        parseTiffExif(tiff, defaultOffsetMinutes)
    } catch (_: Exception) {
        null
    }
}

// ---------------------------------------------------------------- 容器解析

private fun jpegExif(bytes: ByteArray): ByteArray? {
    var pos = 2
    while (pos + 4 <= bytes.size) {
        if (u8(bytes, pos) != 0xFF) {
            pos++
            continue
        }
        val marker = u8(bytes, pos + 1)
        if (marker == 0xFF) {
            pos++
            continue
        }
        // 无长度的标记
        if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) {
            pos += 2
            continue
        }
        // 图像数据开始，之后不会再有 APP1
        if (marker == 0xDA || marker == 0xD9) return null

        val length = be16(bytes, pos + 2)
        if (length < 2) return null
        val dataStart = pos + 4
        val dataEnd = pos + 2 + length
        if (dataEnd > bytes.size) return null

        if (marker == 0xE1 && dataEnd - dataStart >= 6 &&
            u8(bytes, dataStart) == 0x45 && // E
            u8(bytes, dataStart + 1) == 0x78 && // x
            u8(bytes, dataStart + 2) == 0x69 && // i
            u8(bytes, dataStart + 3) == 0x66 && // f
            u8(bytes, dataStart + 4) == 0x00 &&
            u8(bytes, dataStart + 5) == 0x00
        ) {
            return bytes.copyOfRange(dataStart + 6, dataEnd)
        }
        pos = dataEnd
    }
    return null
}

private fun pngExif(bytes: ByteArray): ByteArray? {
    var pos = 8
    while (pos + 12 <= bytes.size) {
        val length = be32(bytes, pos)
        if (length < 0) return null
        val type = pos + 4
        val dataStart = pos + 8
        val dataEnd = dataStart.toLong() + length
        if (dataEnd + 4 > bytes.size.toLong()) return null

        if (bytes[type] == 'e'.code.toByte() && bytes[type + 1] == 'X'.code.toByte() &&
            bytes[type + 2] == 'I'.code.toByte() && bytes[type + 3] == 'f'.code.toByte()
        ) {
            return bytes.copyOfRange(dataStart, dataEnd.toInt())
        }
        if (bytes[type] == 'I'.code.toByte() && bytes[type + 1] == 'E'.code.toByte() &&
            bytes[type + 2] == 'N'.code.toByte() && bytes[type + 3] == 'D'.code.toByte()
        ) {
            return null
        }
        pos = dataEnd.toInt() + 4
    }
    return null
}

private fun webpExif(bytes: ByteArray): ByteArray? {
    if (bytes.size < 12) return null
    if (!matchesAscii(bytes, 0, "RIFF") || !matchesAscii(bytes, 8, "WEBP")) return null
    var pos = 12
    while (pos + 8 <= bytes.size) {
        val size = le32(bytes, pos + 4)
        if (size < 0) return null
        val dataStart = pos + 8
        val dataEnd = dataStart.toLong() + size
        if (dataEnd > bytes.size.toLong()) return null

        if (matchesAscii(bytes, pos, "EXIF")) {
            var start = dataStart
            if (dataEnd - start >= 6 && matchesAscii(bytes, start, "Exif") &&
                bytes[start + 4] == 0.toByte() && bytes[start + 5] == 0.toByte()
            ) {
                start += 6
            }
            return bytes.copyOfRange(start, dataEnd.toInt())
        }
        pos = dataEnd.toInt() + (size and 1)
    }
    return null
}

// ---------------------------------------------------------------- TIFF

private fun parseTiffExif(data: ByteArray, defaultOffsetMinutes: Int?): ExifInfo? {
    if (data.size < 8) return null
    val little = when {
        u8(data, 0) == 0x49 && u8(data, 1) == 0x49 -> true
        u8(data, 0) == 0x4D && u8(data, 1) == 0x4D -> false
        else -> return null
    }
    if (u16(data, 2, little) != 42) return null
    val ifd0 = u32Long(data, 4, little)
    return TiffReader(data, little, defaultOffsetMinutes).parse(ifd0)
}

/** TIFF 的 IFD 走读器。一次性使用，不共享。 */
private class TiffReader(
    private val data: ByteArray,
    private val little: Boolean,
    private val defaultOffsetMinutes: Int?,
) {

    private var make: String? = null
    private var model: String? = null
    private var lens: String? = null
    private var aperture: Double? = null
    private var exposureTime: String? = null
    private var iso: Int? = null
    private var focalLength: Double? = null
    private var orientation: Int? = null
    private var pixelWidth: Int? = null
    private var pixelHeight: Int? = null

    private var dateTimeIfd0: String? = null
    private var dateTimeOriginal: String? = null
    private var offsetOriginal: String? = null
    private var offsetAny: String? = null

    private var gpsLatRef: String? = null
    private var gpsLonRef: String? = null
    private var gpsLatDms: Triple<Double, Double, Double>? = null
    private var gpsLonDms: Triple<Double, Double, Double>? = null
    private var gpsAltitude: Double? = null
    private var gpsAltitudeRef: Int? = null

    private var exifIfdOffset: Long? = null
    private var gpsIfdOffset: Long? = null

    fun parse(ifd0Offset: Long): ExifInfo? {
        parseIfd(ifd0Offset, GROUP_IFD0)
        exifIfdOffset?.let { parseIfd(it, GROUP_EXIF) }
        gpsIfdOffset?.let { parseIfd(it, GROUP_GPS) }
        return build()
    }

    /** 解析一个 IFD（不跟随 next 链：IFD1 是缩略图，不要）。 */
    private fun parseIfd(offset: Long, group: Int) {
        if (offset <= 0L || offset > Int.MAX_VALUE) return
        val start = offset.toInt()
        if (!inRange(start, 2)) return
        val count = u16(start)
        if (count <= 0 || count > MAX_ENTRIES_PER_IFD) return
        for (index in 0 until count) {
            val entry = start + 2 + index * 12
            if (!inRange(entry, 12)) return
            val tag = u16(entry)
            val type = u16(entry + 2)
            val values = u32(entry + 4)
            val unit = typeSize(type)
            if (unit == 0 || values <= 0L || values > MAX_VALUES_PER_ENTRY) continue
            val total = unit.toLong() * values
            if (total > Int.MAX_VALUE) continue
            val at = if (total <= 4L) {
                entry + 8
            } else {
                val pointer = u32(entry + 8)
                if (pointer <= 0L || pointer > Int.MAX_VALUE) continue
                pointer.toInt()
            }
            if (!inRange(at, total.toInt())) continue
            promote(group, tag, type, values.toInt(), at, entry + 8)
        }
    }

    private fun promote(group: Int, tag: Int, type: Int, count: Int, at: Int, inlineAt: Int) {
        when (group) {
            GROUP_IFD0 -> when (tag) {
                0x010F -> make = text(at, count)
                0x0110 -> model = text(at, count)
                0x0112 -> orientation = intAt(at, type)
                0x0132 -> dateTimeIfd0 = text(at, count)
                0x8769 -> exifIfdOffset = u32(inlineAt)
                0x8825 -> gpsIfdOffset = u32(inlineAt)
            }

            GROUP_EXIF -> when (tag) {
                0x829A -> exposureTime = rationalText(at)
                0x829D -> aperture = rationalAt(at)
                0x8827 -> iso = intAt(at, type)
                0x9003 -> dateTimeOriginal = text(at, count)
                0x9010 -> offsetAny = text(at, count)
                0x9011 -> offsetOriginal = text(at, count)
                0x920A -> focalLength = rationalAt(at)
                0xA002 -> pixelWidth = intAt(at, type)
                0xA003 -> pixelHeight = intAt(at, type)
                0xA434 -> lens = text(at, count)
            }

            GROUP_GPS -> when (tag) {
                0x0001 -> gpsLatRef = text(at, count)
                0x0002 -> gpsLatDms = dmsAt(at)
                0x0003 -> gpsLonRef = text(at, count)
                0x0004 -> gpsLonDms = dmsAt(at)
                0x0005 -> gpsAltitudeRef = intAt(at, type)
                0x0006 -> gpsAltitude = rationalAt(at)
            }
        }
    }

    private fun build(): ExifInfo {
        val parts = (dateTimeOriginal ?: dateTimeIfd0)?.let(::exifDateParts)
        val offset = parseOffset(offsetOriginal ?: offsetAny) ?: defaultOffsetMinutes
        val gps = gps()
        return ExifInfo(
            orientation = orientation?.takeIf { it in 1..8 } ?: 1,
            make = make,
            model = model,
            dateTime = dateTimeIfd0,
            lens = lens,
            aperture = aperture?.takeIf { it > 0.0 && it < 1000.0 },
            exposureTime = exposureTime,
            iso = iso?.takeIf { it > 0 },
            focalLengthMm = focalLength?.takeIf { it > 0.0 && it < 10000.0 },
            takenAtLocal = parts?.let(::localText),
            takenAtEpochMillis = parts?.let { values -> offset?.let { epochMillis(values, it) } },
            takenAtOffsetMinutes = offset,
            pixelWidth = pixelWidth?.takeIf { it > 0 },
            pixelHeight = pixelHeight?.takeIf { it > 0 },
            gpsLatitude = gps?.first,
            gpsLongitude = gps?.second,
            gpsAltitudeMeters = gps?.third,
        )
    }

    private fun gps(): Triple<Double, Double, Double?>? {
        val latDms = gpsLatDms ?: return null
        val lonDms = gpsLonDms ?: return null
        val lat = dmsToDegrees(latDms) * if (gpsLatRef.equals("S", ignoreCase = true)) -1.0 else 1.0
        val lon = dmsToDegrees(lonDms) * if (gpsLonRef.equals("W", ignoreCase = true)) -1.0 else 1.0
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        // (0,0) 是“没有定位”，不是几内亚湾
        if (lat == 0.0 && lon == 0.0) return null
        val altitude = gpsAltitude?.let { if (gpsAltitudeRef == 1) -it else it }
        return Triple(lat, lon, altitude)
    }

    private fun u16(at: Int): Int = u16(data, at, little)

    private fun u32(at: Int): Long = u32Long(data, at, little)

    private fun inRange(offset: Int, length: Int): Boolean =
        offset >= 0 && length >= 0 && offset.toLong() + length.toLong() <= data.size.toLong()

    /** ASCII 值：读到 NUL 为止，按 UTF-8 解码。 */
    private fun text(at: Int, count: Int): String? {
        if (count <= 0) return null
        val limit = minOf(count, MAX_TEXT_BYTES)
        var end = 0
        while (end < limit && data[at + end] != 0.toByte()) end++
        if (end == 0) return null
        return data.copyOfRange(at, at + end).decodeToString().trim().ifEmpty { null }
    }

    private fun rationalAt(at: Int): Double? {
        val numerator = u32(at)
        val denominator = u32(at + 4)
        if (denominator == 0L) return null
        return numerator.toDouble() / denominator.toDouble()
    }

    private fun rationalText(at: Int): String? {
        val numerator = u32(at)
        val denominator = u32(at + 4)
        if (denominator == 0L) return null
        return "$numerator/$denominator"
    }

    private fun intAt(at: Int, type: Int): Int? = when (type) {
        TYPE_BYTE -> u8(data, at)
        TYPE_SHORT -> u16(at)
        TYPE_LONG -> u32(at).toInt()
        else -> null
    }

    private fun dmsAt(at: Int): Triple<Double, Double, Double>? {
        val degrees = rationalAt(at) ?: return null
        val minutes = rationalAt(at + 8) ?: return null
        val seconds = rationalAt(at + 16) ?: return null
        return Triple(degrees, minutes, seconds)
    }

    private fun dmsToDegrees(dms: Triple<Double, Double, Double>): Double =
        dms.first + dms.second / 60.0 + dms.third / 3600.0

    private companion object {
        const val GROUP_IFD0: Int = 0
        const val GROUP_EXIF: Int = 1
        const val GROUP_GPS: Int = 2

        const val MAX_ENTRIES_PER_IFD: Int = 512
        const val MAX_VALUES_PER_ENTRY: Long = 64
        const val MAX_TEXT_BYTES: Int = 256

        const val TYPE_BYTE: Int = 1
        const val TYPE_ASCII: Int = 2
        const val TYPE_SHORT: Int = 3
        const val TYPE_LONG: Int = 4
        const val TYPE_RATIONAL: Int = 5
        const val TYPE_SBYTE: Int = 6
        const val TYPE_UNDEFINED: Int = 7
        const val TYPE_SSHORT: Int = 8
        const val TYPE_SLONG: Int = 9
        const val TYPE_SRATIONAL: Int = 10
        const val TYPE_FLOAT: Int = 11
        const val TYPE_DOUBLE: Int = 12

        /** 单个值的字节宽度；0 表示未知类型（跳过）。 */
        fun typeSize(type: Int): Int = when (type) {
            TYPE_BYTE, TYPE_ASCII, TYPE_SBYTE, TYPE_UNDEFINED -> 1
            TYPE_SHORT, TYPE_SSHORT -> 2
            TYPE_LONG, TYPE_SLONG, TYPE_FLOAT -> 4
            TYPE_RATIONAL, TYPE_SRATIONAL, TYPE_DOUBLE -> 8
            else -> 0
        }
    }
}

// ---------------------------------------------------------------- 时间

/** `yyyy-MM-dd HH:mm:ss` 的墙上时间（不折算时区）。 */
private fun localText(parts: IntArray): String =
    "${pad(parts[0], 4)}-${pad(parts[1], 2)}-${pad(parts[2], 2)} " +
        "${pad(parts[3], 2)}:${pad(parts[4], 2)}:${pad(parts[5], 2)}"

/** 墙上时间 + 偏移 → UTC 毫秒；不做 MySQL `TIMESTAMP` 范围裁剪。 */
private fun epochMillis(parts: IntArray, offsetMinutes: Int): Long {
    val days = daysFromCivil(parts[0], parts[1], parts[2])
    val seconds = days * 86_400L +
        parts[3] * 3_600L +
        parts[4] * 60L +
        parts[5] -
        offsetMinutes * 60L
    return seconds * 1_000L
}

/** Howard Hinnant 的 `days_from_civil`：1970-01-01 为 0。 */
private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    var y = year
    if (month <= 2) y -= 1
    val era = (if (y >= 0) y else y - 399) / 400
    val yearOfEra = y - era * 400
    val dayOfYear = (153 * (month + (if (month > 2) -3 else 9)) + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era.toLong() * 146_097L + dayOfEra - 719_468L
}

/** `+08:00` / `+0800` / `Z` → 分钟数；认不出来返回 null。 */
private fun parseOffset(text: String?): Int? {
    val value = text?.trim().orEmpty()
    if (value.isEmpty()) return null
    if (value.equals("Z", ignoreCase = true)) return 0
    val sign = when (value[0]) {
        '+' -> 1
        '-' -> -1
        else -> return null
    }
    val digits = value.substring(1).replace(":", "").replace(".", "")
    if (digits.length < 4) return null
    val hours = digits.substring(0, 2).toIntOrNull() ?: return null
    val minutes = digits.substring(2, 4).toIntOrNull() ?: return null
    if (hours > 23 || minutes > 59) return null
    return sign * (hours * 60 + minutes)
}

/** `yyyy?MM?dd[ T]HH:mm:ss` → `[年, 月, 日, 时, 分, 秒]`；不可信就返回 null。 */
private fun exifDateParts(text: String): IntArray? {
    if (text.length < 19) return null
    val dateSep = text[4]
    if (dateSep != ':' && dateSep != '-' && dateSep != '/') return null
    if (text[7] != dateSep) return null
    if (text[10] != ' ' && text[10] != 'T') return null
    if (text[13] != ':' || text[16] != ':') return null
    val year = text.substring(0, 4).toIntOrNull() ?: return null
    val offsets = intArrayOf(5, 8, 11, 14, 17)
    val parts = IntArray(6)
    parts[0] = year
    for (index in offsets.indices) {
        parts[index + 1] = text.substring(offsets[index], offsets[index] + 2).toIntOrNull() ?: return null
    }
    if (parts[0] !in 1900..2100) return null
    if (parts[1] !in 1..12 || parts[2] !in 1..31) return null
    if (parts[3] !in 0..23 || parts[4] !in 0..59 || parts[5] !in 0..60) return null
    return parts
}

private fun pad(value: Int, width: Int): String = value.toString().padStart(width, '0')

// ---------------------------------------------------------------- 小工具

private fun u8(bytes: ByteArray, offset: Int): Int =
    if (offset in bytes.indices) bytes[offset].toInt() and 0xFF else 0

private fun u16(bytes: ByteArray, offset: Int, little: Boolean): Int {
    if (offset < 0 || offset + 2 > bytes.size) return 0
    val a = bytes[offset].toInt() and 0xFF
    val b = bytes[offset + 1].toInt() and 0xFF
    return if (little) a or (b shl 8) else (a shl 8) or b
}

private fun u32Long(bytes: ByteArray, offset: Int, little: Boolean): Long {
    if (offset < 0 || offset + 4 > bytes.size) return 0L
    val a = (bytes[offset].toLong() and 0xFF)
    val b = (bytes[offset + 1].toLong() and 0xFF)
    val c = (bytes[offset + 2].toLong() and 0xFF)
    val d = (bytes[offset + 3].toLong() and 0xFF)
    return if (little) {
        a or (b shl 8) or (c shl 16) or (d shl 24)
    } else {
        (a shl 24) or (b shl 16) or (c shl 8) or d
    }
}

private fun le32(bytes: ByteArray, offset: Int): Int {
    if (offset < 0 || offset + 4 > bytes.size) return -1
    return (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}

private fun be32(bytes: ByteArray, offset: Int): Int {
    if (offset < 0 || offset + 4 > bytes.size) return -1
    return ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)
}

private fun be16(bytes: ByteArray, offset: Int): Int {
    if (offset < 0 || offset + 2 > bytes.size) return 0
    return ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
}

private fun matchesAscii(bytes: ByteArray, offset: Int, text: String): Boolean {
    if (offset < 0 || offset + text.length > bytes.size) return false
    for (index in text.indices) {
        if (bytes[offset + index] != text[index].code.toByte()) return false
    }
    return true
}
