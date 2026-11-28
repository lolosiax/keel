package moe.lolosia.keel.host

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.util.AttributeKey
import io.ktor.utils.io.*
import kotlinx.io.readByteArray
import moe.lolosia.keel.host.plugin.HostRequestBodies
import moe.lolosia.keel.host.plugin.StoredRequestBody

/**
 * 请求体捕获：Monitoring 阶段读一次，后续分发直接复用。
 *
 * 小请求体留在内存随事件载荷下发；超过上限的落盘，插件经 `ctx.bodyStream()`
 * 分块拉取。这里也负责 1 GiB 硬上限与 413 响应。
 */
internal object HostHttpBodies {

    private val RequestBodyKey = AttributeKey<StoredRequestBody>("keel.http.requestBody")

    /** 小请求体直接随事件载荷下发；超过后落盘，插件按块拉取。 */
    private const val SMALL_BODY_LIMIT = 64 * 1024

    /** 单次请求体硬上限：1 GiB。 */
    private const val MAX_BODY_BYTES = 1024L * 1024 * 1024

    /** 请求体超过硬上限；在 Monitoring 阶段直接回 413。 */
    private class BodyTooLarge : Exception()

    /** 读一次请求体；超过硬上限时回 413 并返回 null。 */
    suspend fun capture(call: ApplicationCall, method: String): StoredRequestBody? {
        val body = try {
            call.read(method)
        } catch (_: BodyTooLarge) {
            HostHttpSupport.respondFailure(call, HttpStatusCode.PayloadTooLarge, "请求体超过上限")
            return null
        }
        call.attributes.put(RequestBodyKey, body)
        return body
    }

    fun get(call: ApplicationCall): StoredRequestBody? = call.attributes.getOrNull(RequestBodyKey)

    fun release(call: ApplicationCall) {
        call.attributes.getOrNull(RequestBodyKey)?.let { HostRequestBodies.release(it) }
    }

    /**
     * 必须按字节读：WebDAV 的 PUT 是二进制，`receiveText()` 会按 UTF-8 解码把内容弄坏。
     * 走 `receiveChannel()` 而不是 `receive<ByteArray>()`：后者在空 body 的 OPTIONS
     * 上会让 Ktor 的转换器解空指针（release 构建直接 ACCESS_VIOLATION）。
     */
    private suspend fun ApplicationCall.read(method: String): StoredRequestBody {
        if (method.equals("GET", ignoreCase = true) || method.equals("HEAD", ignoreCase = true)) {
            return HostRequestBodies.memory(ByteArray(0))
        }
        val contentLength = request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: -1
        if (contentLength > MAX_BODY_BYTES) throw BodyTooLarge()
        if (contentLength == 0L) return HostRequestBodies.memory(ByteArray(0))

        val channel = receiveChannel()
        if (contentLength in 1L..SMALL_BODY_LIMIT.toLong()) {
            return HostRequestBodies.memory(channel.readRemaining(contentLength).readByteArray())
        }

        val spool = HostRequestBodies.openSpool()
        try {
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read <= 0) break
                total += read
                if (total > MAX_BODY_BYTES) throw BodyTooLarge()
                spool.append(buffer, read)
            }
            return spool.finish()
        } catch (t: Throwable) {
            spool.abort()
            throw t
        }
    }
}
