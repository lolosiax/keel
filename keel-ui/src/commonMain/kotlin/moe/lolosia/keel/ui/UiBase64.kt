package moe.lolosia.keel.ui

/**
 * 极简 Base64 编解码，用于 WebView 外层 JSON 信封承载 CBOR 字节。
 *
 * 不依赖平台 API，common / wasmJs / native 行为一致。
 */
object UiBase64 {

    private const val ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var index = 0
        while (index < bytes.size) {
            val b0 = bytes[index].toInt() and 0xFF
            val b1 = if (index + 1 < bytes.size) bytes[index + 1].toInt() and 0xFF else 0
            val b2 = if (index + 2 < bytes.size) bytes[index + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(ALPHABET[(triple shr 18) and 0x3F])
            out.append(ALPHABET[(triple shr 12) and 0x3F])
            out.append(if (index + 1 < bytes.size) ALPHABET[(triple shr 6) and 0x3F] else '=')
            out.append(if (index + 2 < bytes.size) ALPHABET[triple and 0x3F] else '=')
            index += 3
        }
        return out.toString()
    }

    fun decode(text: String): ByteArray {
        if (text.isEmpty()) return ByteArray(0)
        val out = ArrayList<Byte>(text.length / 4 * 3)
        var index = 0
        while (index + 3 < text.length) {
            val c0 = value(text[index])
            val c1 = value(text[index + 1])
            val c2 = if (text[index + 2] == '=') -1 else value(text[index + 2])
            val c3 = if (text[index + 3] == '=') -1 else value(text[index + 3])
            if (c0 < 0 || c1 < 0) throw IllegalArgumentException("非法 base64 字符")
            val triple = (c0 shl 18) or (c1 shl 12) or
                ((if (c2 >= 0) c2 else 0) shl 6) or (if (c3 >= 0) c3 else 0)
            out += ((triple shr 16) and 0xFF).toByte()
            if (c2 >= 0) out += ((triple shr 8) and 0xFF).toByte()
            if (c3 >= 0) out += (triple and 0xFF).toByte()
            index += 4
        }
        return out.toByteArray()
    }

    private fun value(ch: Char): Int = when (ch) {
        in 'A'..'Z' -> ch - 'A'
        in 'a'..'z' -> ch - 'a' + 26
        in '0'..'9' -> ch - '0' + 52
        '+' -> 62
        '/' -> 63
        else -> -1
    }
}
