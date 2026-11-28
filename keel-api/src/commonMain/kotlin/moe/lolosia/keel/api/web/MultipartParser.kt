package moe.lolosia.keel.api.web

/**
 * `multipart/form-data` 的最小解析器。
 *
 * 只处理线性边界、普通头部与单层 part；嵌套 multipart 不支持。
 * 解析在已读入内存的字节上进行，单次请求的大小由调用方限制。
 */
internal object MultipartParser {

    /** 从 `Content-Type` 中取 boundary；不是 multipart/form-data 时返回 null。 */
    fun boundaryOf(contentType: String?): String? {
        if (contentType == null) return null
        val parts = contentType.split(';').map(String::trim)
        if (!parts.firstOrNull().orEmpty().startsWith("multipart/form-data", ignoreCase = true)) return null
        return parts.drop(1)
            .firstOrNull { it.startsWith("boundary=", ignoreCase = true) }
            ?.substringAfter('=')
            ?.trim()
            ?.trim('"')
            ?.takeIf { it.isNotEmpty() }
    }

    /** 按 [boundary] 切分 [body]；忽略前导内容与结尾标记。 */
    fun parse(body: ByteArray, boundary: String): List<FormPart> {
        val delimiter = "--$boundary".encodeToByteArray()
        val partSeparator = "\r\n".encodeToByteArray() + delimiter
        val headerEndMarker = "\r\n\r\n".encodeToByteArray()
        val parts = mutableListOf<FormPart>()

        var cursor = indexOf(body, delimiter, 0)
        while (cursor >= 0) {
            var afterDelimiter = cursor + delimiter.size
            if (afterDelimiter + 1 < body.size &&
                body[afterDelimiter].toInt() == '-'.code &&
                body[afterDelimiter + 1].toInt() == '-'.code
            ) {
                break
            }
            if (afterDelimiter + 1 < body.size &&
                body[afterDelimiter].toInt() == '\r'.code &&
                body[afterDelimiter + 1].toInt() == '\n'.code
            ) {
                afterDelimiter += 2
            }

            val headerEnd = indexOf(body, headerEndMarker, afterDelimiter)
            if (headerEnd < 0) break
            val headers = parseHeaders(body.decodeToString(afterDelimiter, headerEnd))
            val contentStart = headerEnd + headerEndMarker.size
            val next = indexOf(body, partSeparator, contentStart)
            val contentEnd = if (next < 0) body.size else next
            val disposition = headerValue(headers, "Content-Disposition")
            parts += FormPart(
                name = dispositionParam(disposition, "name"),
                fileName = dispositionParam(disposition, "filename"),
                headers = headers,
                bytes = body.copyOfRange(contentStart, contentEnd),
            )
            if (next < 0) break
            cursor = next + 2
        }
        return parts
    }
}

private fun parseHeaders(text: String): Map<String, String> =
    text.split("\r\n")
        .mapNotNull { line ->
            val split = line.indexOf(':')
            if (split <= 0) null
            else line.substring(0, split).trim() to line.substring(split + 1).trim()
        }
        .toMap()

private fun headerValue(headers: Map<String, String>, name: String): String? =
    headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

private val NAME_PATTERN = Regex("""(?i)(?:^|[;\s])name="([^"]*)"""")
private val FILE_NAME_PATTERN = Regex("""(?i)filename="([^"]*)""")

private fun dispositionParam(disposition: String?, key: String): String? {
    if (disposition == null) return null
    val pattern = if (key == "filename") FILE_NAME_PATTERN else NAME_PATTERN
    return pattern.find(disposition)?.groupValues?.get(1)
}

private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
    if (needle.isEmpty()) return from
    if (from < 0) return -1
    outer@ for (index in from..haystack.size - needle.size) {
        for (offset in needle.indices) {
            if (haystack[index + offset] != needle[offset]) continue@outer
        }
        return index
    }
    return -1
}
