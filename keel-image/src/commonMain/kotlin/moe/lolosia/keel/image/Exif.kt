package moe.lolosia.keel.image

/**
 * 最小 EXIF 解析：只取 orientation / make / model / dateTime。
 *
 * 不引入 libexif（LGPL）；JPEG 的 APP1、PNG 的 `eXIf`、WebP 的 RIFF `EXIF`
 * 都在 Kotlin 侧按 TIFF 结构读取，任何越界 / 异常结构都按“没有 EXIF”处理。
 */
internal fun parseExif(bytes: ByteArray, format: ImageFormat): ExifInfo? {
    val tiff = when (format) {
        ImageFormat.JPEG -> jpegExif(bytes)
        ImageFormat.PNG -> pngExif(bytes)
        ImageFormat.WEBP -> webpExif(bytes)
        else -> null
    } ?: return null
    return try {
        parseTiffExif(tiff)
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

private fun parseTiffExif(data: ByteArray): ExifInfo? {
    if (data.size < 8) return null
    val little = when {
        u8(data, 0) == 0x49 && u8(data, 1) == 0x49 -> true
        u8(data, 0) == 0x4D && u8(data, 1) == 0x4D -> false
        else -> return null
    }
    if (u16(data, 2, little) != 42) return null

    val ifdOffset = u32(data, 4, little).toLong()
    if (ifdOffset < 0 || ifdOffset + 2 > data.size.toLong()) return null
    val entryCount = u16(data, ifdOffset.toInt(), little)

    var orientation = 1
    var make: String? = null
    var model: String? = null
    var dateTime: String? = null

    for (index in 0 until entryCount) {
        val entry = ifdOffset.toInt() + 2 + index * 12
        if (entry < 0 || entry + 12 > data.size) break
        val tag = u16(data, entry, little)
        val type = u16(data, entry + 2, little)
        val count = u32(data, entry + 4, little).toLong()
        when (tag) {
            0x0112 -> if (type == 3 && count >= 1) orientation = u16(data, entry + 8, little)
            0x010F -> make = asciiValue(data, entry, count, little)
            0x0110 -> model = asciiValue(data, entry, count, little)
            0x0132 -> dateTime = asciiValue(data, entry, count, little)
        }
    }

    if (orientation !in 1..8) orientation = 1
    return ExifInfo(orientation = orientation, make = make, model = model, dateTime = dateTime)
}

private fun asciiValue(data: ByteArray, entry: Int, count: Long, little: Boolean): String? {
    if (count <= 0 || count > 4096) return null
    val start = if (count <= 4) entry + 8 else u32(data, entry + 8, little)
    val end = start.toLong() + count
    if (start < 0 || end > data.size.toLong()) return null

    var textEnd = start
    while (textEnd < end && data[textEnd] != 0.toByte()) textEnd++
    if (textEnd == start) return null
    return data.decodeToString(start, textEnd)
}

// ---------------------------------------------------------------- 小工具

private fun u8(bytes: ByteArray, offset: Int): Int =
    if (offset in bytes.indices) bytes[offset].toInt() and 0xFF else 0

private fun u16(bytes: ByteArray, offset: Int, little: Boolean): Int {
    if (offset < 0 || offset + 2 > bytes.size) return 0
    val a = bytes[offset].toInt() and 0xFF
    val b = bytes[offset + 1].toInt() and 0xFF
    return if (little) a or (b shl 8) else (a shl 8) or b
}

private fun u32(bytes: ByteArray, offset: Int, little: Boolean): Int {
    if (offset < 0 || offset + 4 > bytes.size) return -1
    return if (little) le32(bytes, offset) else be32(bytes, offset)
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
