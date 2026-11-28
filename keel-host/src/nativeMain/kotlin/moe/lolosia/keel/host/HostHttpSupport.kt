package moe.lolosia.keel.host

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.util.AttributeKey

/**
 * Host HTTP 的共享小工具：响应日志片段、错误信封与 Bearer 解析。
 *
 * 这些逻辑被路由分发与站点出口共用，放在单独对象里避免两边各写一份。
 */
internal object HostHttpSupport {

    /** 出站日志要打印的响应片段，由具体 handler 在响应前写入。 */
    val ResponseSnippetKey = AttributeKey<String>("keel.http.responseSnippet")

    private const val BODY_LIMIT = 200

    fun snippet(bytes: ByteArray): String {
        val text = bytes.decodeToString()
        return if (text.length <= BODY_LIMIT) text else
            text.take(BODY_LIMIT) + "...(${text.length - BODY_LIMIT} more)"
    }

    suspend fun respondLoggedText(
        call: ApplicationCall,
        text: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ) {
        call.attributes.put(ResponseSnippetKey, snippet(text.encodeToByteArray()))
        call.respondText(text, status = status)
    }

    /** 与前端约定的错误体：`{ "data": null, "code": <status>, "msg": "..." }`。 */
    fun errorBody(code: Int, message: String): String =
        """{"data":null,"code":$code,"msg":${jsonString(message)}}"""

    /** 认证 / 授权失败：直接回 JSON 信封，不再进插件。 */
    suspend fun respondFailure(call: ApplicationCall, status: HttpStatusCode, message: String) {
        val body = errorBody(status.value, message)
        call.attributes.put(ResponseSnippetKey, snippet(body.encodeToByteArray()))
        call.respondText(body, ContentType.Application.Json, status)
    }

    /** 取 `Authorization: Bearer <token>`；头名大小写不敏感。 */
    fun bearerToken(headers: Map<String, String>): String? =
        headers.entries
            .firstOrNull { it.key.equals("Authorization", ignoreCase = true) }
            ?.value
            ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substring(7)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun jsonString(text: String): String = buildString {
        append('"')
        for (ch in text) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }
}
