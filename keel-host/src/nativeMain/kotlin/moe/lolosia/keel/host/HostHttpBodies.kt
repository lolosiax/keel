package moe.lolosia.keel.host

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.util.AttributeKey
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.launch
import kotlinx.io.readByteArray
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.host.plugin.HostRequestBodies
import moe.lolosia.keel.host.plugin.StoredRequestBody

/**
 * 请求体捕获：Monitoring 阶段接上，后续分发直接复用。
 *
 * - 小请求体（≤ 64 KiB）一次读完，随事件载荷下发；
 * - 大请求体 / 分块传输（长度未知）不阻塞分发：立刻返回一个在途句柄，
 *   由独立的接收协程边收边投进有界队列，插件经 `ctx.bodyStream()` 拉多少收多少；
 * - 请求体超过 1 GiB 硬上限时回 413（已知长度在分发前拦，未知长度在接收中中断）。
 */
internal object HostHttpBodies {

    private val RequestBodyKey = AttributeKey<StoredRequestBody>("keel.http.requestBody")

    private val ReaderJobKey = AttributeKey<Job>("keel.http.bodyReader")

    /** 小请求体直接随事件载荷下发；超过后改走边收边处理。 */
    private const val SMALL_BODY_LIMIT = 64 * 1024

    /** 单次请求体硬上限：1 GiB。 */
    private const val MAX_BODY_BYTES = 1024L * 1024 * 1024

    /** 单次网络读取的块大小。 */
    private const val LIVE_CHUNK_BYTES = 64 * 1024

    /** 接收协程的作用域：每个请求一个 Job，释放时取消。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 请求体超过硬上限；在 Monitoring 阶段直接回 413。 */
    private class BodyTooLarge : Exception()

    /** 接上请求体；超过硬上限时回 413 并返回 null。 */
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
        call.attributes.getOrNull(ReaderJobKey)?.cancel()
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

        // 大请求体 / 分块传输：先把句柄交出去，接收在后台继续
        val live = HostRequestBodies.openLive(contentLength)
        attributes.put(ReaderJobKey, scope.launch { pumpBody(channel, live) })
        return live.body
    }

    /** 把网络通道里的块搬进在途队列；队列满时挂起，形成背压。 */
    private suspend fun pumpBody(channel: ByteReadChannel, live: HostRequestBodies.Live) {
        val buffer = ByteArray(LIVE_CHUNK_BYTES)
        var total = 0L
        try {
            while (true) {
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read <= 0) break
                total += read
                if (total > MAX_BODY_BYTES) {
                    live.abort(BodyTooLarge())
                    Log.warn("请求体超过 ${MAX_BODY_BYTES} 字节上限，已中断接收", tag = "Http")
                    return
                }
                live.append(buffer.copyOf(read), read)
            }
            live.finish()
        } catch (t: Throwable) {
            live.abort(t)
            // 请求已被释放 / 插件提前应答时队列关闭，不是接收失败
            if (t !is CancellationException && t !is ClosedSendChannelException) {
                Log.warn("请求体接收中断：${t.message}", tag = "Http")
            }
        }
    }
}
