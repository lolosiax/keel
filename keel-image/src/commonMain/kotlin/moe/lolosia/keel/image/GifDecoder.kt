package moe.lolosia.keel.image

/**
 * GIF 首帧解码（纯 Kotlin）。
 *
 * 只支持 v1 语义：解第一帧、记录透明色与 interlace、合成到逻辑屏幕；
 * 后续帧、处置模式与循环次数不处理。
 */
internal fun decodeGif(bytes: ByteArray, maxEdge: Int = Int.MAX_VALUE): ImageData {
    val cursor = GifCursor(bytes)
    val magic = cursor.string(6)
    if (magic != "GIF87a" && magic != "GIF89a") throw ImageException("invalid GIF header")

    val screenWidth = cursor.u16()
    val screenHeight = cursor.u16()
    if (screenWidth <= 0 || screenHeight <= 0) {
        throw ImageException("invalid GIF size ${screenWidth}x$screenHeight")
    }
    val packed = cursor.u8()
    val background = cursor.u8()
    cursor.u8() // aspect ratio

    val longest = maxOf(screenWidth, screenHeight)
    val scale = if (maxEdge >= longest) 1.0 else maxEdge.toDouble() / longest
    val targetWidth = maxOf(1, (screenWidth * scale).toInt())
    val targetHeight = maxOf(1, (screenHeight * scale).toInt())
    val canvas = ByteArray(targetWidth * targetHeight * 4)
    val globalTable = if (packed and 0x80 != 0) readColorTable(cursor, packed and 0x07) else null
    var transparentIndex = -1

    while (true) {
        when (val block = cursor.u8()) {
            0x3B -> throw ImageException("GIF has no image")

            0x21 -> {
                val label = cursor.u8()
                if (label == 0xF9) {
                    val size = cursor.u8()
                    if (size < 4) throw ImageException("invalid GIF graphics control block")
                    val flags = cursor.u8()
                    cursor.u8() // delay low
                    cursor.u8() // delay high
                    val index = cursor.u8()
                    transparentIndex = if (flags and 0x01 != 0) index else -1
                    if (cursor.u8() != 0) throw ImageException("invalid GIF graphics control terminator")
                } else {
                    cursor.skipSubBlocks()
                }
            }

            0x2C -> {
                val left = cursor.u16()
                val top = cursor.u16()
                val width = cursor.u16()
                val height = cursor.u16()
                if (width <= 0 || height <= 0) throw ImageException("invalid GIF frame ${width}x$height")

                val imageFlags = cursor.u8()
                val localTable = if (imageFlags and 0x80 != 0) {
                    readColorTable(cursor, imageFlags and 0x07)
                } else {
                    null
                }
                val palette = localTable ?: globalTable ?: throw ImageException("GIF has no palette")
                val minimumCodeSize = cursor.u8()
                val compressed = cursor.readSubBlocks()
                val indices = lzwDecode(compressed, minimumCodeSize, width * height)

                if (transparentIndex < 0 && globalTable != null && background in globalTable.indices) {
                    fillBackground(canvas, globalTable[background])
                }
                composeFrame(
                    canvas = canvas,
                    screenWidth = targetWidth,
                    screenHeight = targetHeight,
                    scale = scale,
                    left = left,
                    top = top,
                    width = width,
                    height = height,
                    interlaced = imageFlags and 0x40 != 0,
                    palette = palette,
                    indices = indices,
                    transparentIndex = transparentIndex,
                )
                return ImageData(targetWidth, targetHeight, canvas, ImageFormat.GIF)
            }

            else -> throw ImageException("unexpected GIF block 0x${block.toString(16)}")
        }
    }
}

private class GifCursor(private val data: ByteArray) {
    private var position = 0

    fun u8(): Int {
        if (position >= data.size) throw ImageException("truncated GIF")
        return data[position++].toInt() and 0xFF
    }

    fun u16(): Int = u8() or (u8() shl 8)

    fun string(length: Int): String {
        if (position + length > data.size) throw ImageException("truncated GIF")
        val text = data.decodeToString(position, position + length)
        position += length
        return text
    }

    fun readSubBlocks(): ByteArray {
        var size = 0
        var scan = position
        while (true) {
            if (scan >= data.size) throw ImageException("truncated GIF")
            val length = data[scan].toInt() and 0xFF
            scan++
            if (length == 0) break
            size += length
            scan += length
        }
        val output = ByteArray(size)
        var written = 0
        while (true) {
            val length = u8()
            if (length == 0) return output
            if (position + length > data.size) throw ImageException("truncated GIF")
            data.copyInto(output, written, position, position + length)
            written += length
            position += length
        }
    }

    fun skipSubBlocks() {
        while (true) {
            val length = u8()
            if (length == 0) return
            position += length
            if (position > data.size) throw ImageException("truncated GIF")
        }
    }
}

private fun readColorTable(cursor: GifCursor, sizeBits: Int): IntArray {
    val count = 1 shl (sizeBits + 1)
    val colors = IntArray(count)
    for (index in colors.indices) {
        val red = cursor.u8()
        val green = cursor.u8()
        val blue = cursor.u8()
        colors[index] = (red shl 16) or (green shl 8) or blue
    }
    return colors
}

private fun fillBackground(canvas: ByteArray, rgb: Int) {
    val red = ((rgb shr 16) and 0xFF).toByte()
    val green = ((rgb shr 8) and 0xFF).toByte()
    val blue = (rgb and 0xFF).toByte()
    var offset = 0
    while (offset < canvas.size) {
        canvas[offset] = red
        canvas[offset + 1] = green
        canvas[offset + 2] = blue
        canvas[offset + 3] = 255.toByte()
        offset += 4
    }
}

private fun composeFrame(
    canvas: ByteArray,
    screenWidth: Int,
    screenHeight: Int,
    scale: Double,
    left: Int,
    top: Int,
    width: Int,
    height: Int,
    interlaced: Boolean,
    palette: IntArray,
    indices: ByteArray,
    transparentIndex: Int,
) {
    val rowOrder = if (interlaced) interlaceOrder(height) else null
    for (row in 0 until height) {
        val canvasY = top + (rowOrder?.get(row) ?: row)
        val targetY = (canvasY * scale).toInt()
        if (targetY !in 0 until screenHeight) continue
        val rowOffset = row * width
        for (x in 0 until width) {
            val canvasX = left + x
            val targetX = (canvasX * scale).toInt()
            if (targetX !in 0 until screenWidth) continue
            val paletteIndex = indices[rowOffset + x].toInt() and 0xFF
            if (paletteIndex == transparentIndex || paletteIndex >= palette.size) continue
            val rgb = palette[paletteIndex]
            val offset = (targetY * screenWidth + targetX) * 4
            canvas[offset] = ((rgb shr 16) and 0xFF).toByte()
            canvas[offset + 1] = ((rgb shr 8) and 0xFF).toByte()
            canvas[offset + 2] = (rgb and 0xFF).toByte()
            canvas[offset + 3] = 255.toByte()
        }
    }
}

private fun interlaceOrder(height: Int): IntArray = buildList {
    for ((start, step) in listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2)) {
        var row = start
        while (row < height) {
            add(row)
            row += step
        }
    }
}.toIntArray()

private fun lzwDecode(data: ByteArray, minimumCodeSize: Int, pixelCount: Int): ByteArray {
    if (minimumCodeSize !in 2..8) throw ImageException("invalid GIF LZW code size $minimumCodeSize")

    val clearCode = 1 shl minimumCodeSize
    val endCode = clearCode + 1
    val prefix = IntArray(4096) { -1 }
    val suffix = IntArray(4096) { 0 }
    for (index in 0 until clearCode) suffix[index] = index

    val output = ByteArray(pixelCount)
    val stack = IntArray(4096)
    val bits = GifBitReader(data)
    var codeSize = minimumCodeSize + 1
    var nextCode = endCode + 1
    var previous = -1
    var written = 0

    while (written < pixelCount) {
        val code = bits.read(codeSize) ?: break
        if (code == clearCode) {
            codeSize = minimumCodeSize + 1
            nextCode = endCode + 1
            previous = -1
            continue
        }
        if (code == endCode) break

        val inDictionary = code < nextCode
        if (!inDictionary && !(code == nextCode && previous >= 0)) {
            throw ImageException("invalid GIF LZW code $code")
        }

        var current = if (inDictionary) code else previous
        var depth = 0
        while (current >= 0) {
            if (depth >= stack.size) throw ImageException("GIF LZW chain too long")
            stack[depth++] = suffix[current]
            current = prefix[current]
        }
        val first = stack[depth - 1]

        for (index in depth - 1 downTo 0) {
            if (written < pixelCount) output[written++] = stack[index].toByte()
        }
        if (!inDictionary && written < pixelCount) {
            output[written++] = first.toByte()
        }

        if (previous >= 0 && nextCode < 4096) {
            prefix[nextCode] = previous
            suffix[nextCode] = first
            nextCode++
            if (nextCode == (1 shl codeSize) && codeSize < 12) codeSize++
        }
        previous = code
    }

    if (written < pixelCount) throw ImageException("GIF LZW ended early ($written/$pixelCount)")
    return output
}

private class GifBitReader(private val data: ByteArray) {
    private var bit = 0

    fun read(size: Int): Int? {
        if (bit + size > data.size * 8) return null
        var value = 0
        for (index in 0 until size) {
            val byteIndex = (bit + index) ushr 3
            val bitIndex = (bit + index) and 7
            val bitValue = (data[byteIndex].toInt() ushr bitIndex) and 1
            value = value or (bitValue shl index)
        }
        bit += size
        return value
    }
}
