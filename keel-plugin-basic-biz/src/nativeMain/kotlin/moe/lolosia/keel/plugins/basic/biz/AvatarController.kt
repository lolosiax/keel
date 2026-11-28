package moe.lolosia.keel.plugins.basic.biz

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.web.*
import moe.lolosia.keel.plugins.basic.biz.db.UserRepository

/**
 * 头像上传（前端 `setAvatar`：`PUT /api/user/avatar?id=<uuid>`，multipart 字段名 `file`）。
 *
 * 该路径在 Host 的鉴权白名单里（同名的 GET 要给 `<img src>` 用、带不了请求头），
 * 所以上传必须自己校验登录态 —— 白名单只免掉「没登录就 401」，不是免鉴权。
 * Ktor 侧不解析 multipart，Host 只把原始字节交过来，这里做最小解析。
 */
@Controller("/api")
object AvatarController {

    @Serializable
    class EmptyResult

    @PUT("/user/avatar")
    suspend fun upload(ctx: Context, @Query("id") id: String?): EmptyResult {
        val operator = ctx.userId() ?: throw ApiException(401, "身份认证失败，请重新登录")
        val target = id?.takeIf { it.isNotBlank() } ?: operator
        val request = ctx.request()
        if (request.body.size > MAX_AVATAR_BYTES) throw ApiException(413, "头像不能超过 2MB")

        val contentType = request.headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value
        val part = parseMultipart(request.body, contentType, "file")
            ?: throw ApiException(400, "缺少上传文件（字段名 file）")

        val name = "$target.${avatarExtension(part.fileName)}"
        ctx.plugin.server.storage.write("image/avatar/$name", part.bytes)
        UserRepository.updateAvatar(target, name, operator)
        return EmptyResult()
    }
}

/** 头像上限 2MB，与前端 `use-avatar.ts` 的校验一致。 */
private const val MAX_AVATAR_BYTES: Int = 2 * 1024 * 1024

/** 允许的扩展名，首个是兜底值。 */
private val AVATAR_EXTENSIONS: List<String> = listOf("png", "jpg", "jpeg")

private val CRLF: Int = '\r'.code
private val LF: Int = '\n'.code
private val HEADER_END: ByteArray = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
private val NAME_PATTERN: Regex = Regex("""(?i)(?:^|[;\s])name="([^"]*)"""")
private val FILE_NAME_PATTERN: Regex = Regex("""(?i)filename="([^"]*)"""")

/** multipart 里一个部分的原始字节与上传文件名。 */
private class MultipartPart(val fileName: String?, val bytes: ByteArray)

/**
 * 从 `multipart/form-data` 里取出名为 [field] 的第一个部分。
 *
 * 只实现取文件所需的最小语义：按 boundary 切分、解析 `Content-Disposition`、
 * 保留原始字节；嵌套 multipart 与多字段表单不支持。
 */
private fun parseMultipart(body: ByteArray, contentType: String?, field: String): MultipartPart? {
    val boundary = contentType?.split(';')
        ?.map(String::trim)
        ?.firstOrNull { it.startsWith("boundary=", ignoreCase = true) }
        ?.substringAfter('=')
        ?.trim('"')
        ?.takeIf { it.isNotEmpty() }
        ?: return null

    val delimiter = "--$boundary".encodeToByteArray()
    val partSeparator = "\r\n".encodeToByteArray() + delimiter
    var cursor = indexOfBytes(body, delimiter, 0)
    while (cursor >= 0) {
        val afterDelimiter = cursor + delimiter.size
        // 结束标记是 `--boundary--`
        if (afterDelimiter + 1 < body.size &&
            body[afterDelimiter].toInt() == '-'.code &&
            body[afterDelimiter + 1].toInt() == '-'.code
        ) {
            return null
        }
        // 跳过 delimiter 后面的 CRLF
        val contentStart = afterDelimiter + if (afterDelimiter + 1 < body.size &&
            body[afterDelimiter].toInt() == CRLF &&
            body[afterDelimiter + 1].toInt() == LF
        ) 2 else 0

        val headerEnd = indexOfBytes(body, HEADER_END, contentStart)
        if (headerEnd < 0) return null
        val headers = body.decodeToString(startIndex = contentStart, endIndex = headerEnd)
        val next = indexOfBytes(body, partSeparator, headerEnd + HEADER_END.size)
        if (next < 0) return null
        val partStart = headerEnd + HEADER_END.size
        val part = MultipartPart(
            fileName = FILE_NAME_PATTERN.find(headers)?.groupValues?.get(1),
            bytes = body.copyOfRange(partStart, next),
        )
        val name = NAME_PATTERN.find(headers)?.groupValues?.get(1)
        if (name == field) return part
        cursor = next + 2
    }
    return null
}

/** 字节级查找；2MB 以内的请求用朴素匹配足够。 */
private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int): Int {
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

/** 从上传文件名取扩展名；白名单外一律 `png`。 */
private fun avatarExtension(fileName: String?): String {
    val extension = fileName?.substringAfterLast('.', "")?.lowercase().orEmpty()
    return if (extension in AVATAR_EXTENSIONS) extension else AVATAR_EXTENSIONS.first()
}
