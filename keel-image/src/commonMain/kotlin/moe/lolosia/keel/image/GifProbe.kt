package moe.lolosia.keel.image

/** GIF 头部探测：宽高取逻辑屏幕，动画标记靠扫描块结构（不解压 LZW）。 */
internal fun probeGif(bytes: ByteArray): ImageInfo? {
    if (bytes.size < 13) return null
    if (!matchesAsciiInternal(bytes, 0, "GIF8")) return null
    val width = le16(bytes, 6)
    val height = le16(bytes, 8)
    if (width <= 0 || height <= 0) return null

    val packed = u8Internal(bytes, 10)
    var pos = 13
    if (packed and 0x80 != 0) pos += 3 * (1 shl ((packed and 0x07) + 1))

    var imageCount = 0
    while (pos < bytes.size) {
        when (u8Internal(bytes, pos)) {
            0x3B -> break // trailer
            0x21 -> { // extension
                pos += 2
                pos = skipSubBlocks(bytes, pos)
            }

            0x2C -> { // image descriptor
                imageCount++
                if (imageCount >= 2) {
                    return ImageInfo(width, height, ImageFormat.GIF, animated = true, frameCount = 0)
                }
                if (pos + 10 > bytes.size) break
                val localPacked = u8Internal(bytes, pos + 9)
                pos += 10
                if (localPacked and 0x80 != 0) {
                    pos += 3 * (1 shl ((localPacked and 0x07) + 1))
                }
                pos += 1 // LZW minimum code size
                pos = skipSubBlocks(bytes, pos)
            }

            else -> break
        }
    }
    return ImageInfo(width, height, ImageFormat.GIF, animated = false, frameCount = 1)
}

/** 动画 WebP 的顶层块里一定有 ANIM / ANMF；VP8X 的 animation 位也一并认。 */
internal fun isAnimatedWebp(bytes: ByteArray): Boolean {
    if (bytes.size < 12) return false
    if (!matchesAsciiInternal(bytes, 0, "RIFF") || !matchesAsciiInternal(bytes, 8, "WEBP")) return false
    var pos = 12
    while (pos + 8 <= bytes.size) {
        val type = pos
        val size = le32Internal(bytes, pos + 4)
        if (size < 0) return false
        if (matchesAsciiInternal(bytes, type, "ANIM") || matchesAsciiInternal(bytes, type, "ANMF")) {
            return true
        }
        if (matchesAsciiInternal(bytes, type, "VP8X") && pos + 9 <= bytes.size) {
            if ((u8Internal(bytes, pos + 8) and 0x02) != 0) return true
        }
        val dataEnd = pos + 8L + size
        if (dataEnd > bytes.size.toLong()) return false
        pos = dataEnd.toInt() + (size and 1)
    }
    return false
}

private fun skipSubBlocks(bytes: ByteArray, start: Int): Int {
    var pos = start
    while (pos < bytes.size) {
        val length = u8Internal(bytes, pos)
        pos++
        if (length == 0) return pos
        pos += length
    }
    return bytes.size
}

private fun u8Internal(bytes: ByteArray, offset: Int): Int =
    if (offset in bytes.indices) bytes[offset].toInt() and 0xFF else 0

private fun le16(bytes: ByteArray, offset: Int): Int {
    if (offset < 0 || offset + 2 > bytes.size) return 0
    return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
}

private fun le32Internal(bytes: ByteArray, offset: Int): Int {
    if (offset < 0 || offset + 4 > bytes.size) return -1
    return (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}

private fun matchesAsciiInternal(bytes: ByteArray, offset: Int, text: String): Boolean {
    if (offset < 0 || offset + text.length > bytes.size) return false
    for (index in text.indices) {
        if (bytes[offset + index] != text[index].code.toByte()) return false
    }
    return true
}
