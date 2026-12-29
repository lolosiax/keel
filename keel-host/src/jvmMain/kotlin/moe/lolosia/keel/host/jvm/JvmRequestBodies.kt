package moe.lolosia.keel.host.jvm

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.util.AttributeKey
import io.ktor.utils.io.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.launch
import kotlinx.io.readByteArray
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.host.HttpBodyReply

/**
 * 一次 HTTP 请求体在 JVM Host 侧的存放方式。
 *
 * - 小请求体留在 [memory]，随 `HttpRouteRequest` 一次性交给插件；
 * - 大请求体 / 分块传输走 [chunks]：Ktor 侧一边收一边投进有界队列，
 *   插件经 `HostSubjects.HTTP_BODY` 拉到就返回数据，暂时没有就回 `pending`。
 *
 * 与 Native 的 `StoredRequestBody` 语义一致；JVM 侧不需要落盘，
 * 在途队列本身就把背压传回客户端。
 */
internal class JvmStoredBody private constructor(
    val id: String?,
    private val memory: ByteArray?,
    private val chunks: Channel<ByteArray>?,
    val length: Long,
) {

    private var owner: Long? = null

    /** 是否走分块读取。 */
    val streaming: Boolean get() = id != null

    fun memoryBytes(): ByteArray = memory ?: ByteArray(0)

    /**
     * 读取下一块；只有分块请求体需要调用。
     *
     * 首次读取会绑定 [pluginId]，之后不允许其它插件读取同一请求体。
     * 在途请求体没有可用数据时返回 `pending`，插件稍后重试。
     */
    @Synchronized
    fun read(pluginId: Long): HttpBodyReply {
        val streamId = id ?: return HttpBodyReply(eof = true)
        val current = owner
        if (current == null) {
            owner = pluginId
        } else {
            require(current == pluginId) {
                "请求体 $streamId 属于插件 $current，不能被 $pluginId 读取"
            }
        }

        val live = chunks ?: return HttpBodyReply(eof = true)
        val result = live.tryReceive()
        if (result.isSuccess) return HttpBodyReply(bytes = result.getOrThrow())
        if (result.isClosed) {
            val cause = result.exceptionOrNull()
            // 客户端断开 / 超限：让插件看到失败，而不是把截断当成正常结束
            if (cause != null && cause !is ClosedReceiveChannelException && cause !is CancellationException) {
                throw IllegalStateException("请求体接收失败：${cause.message}", cause)
            }
            return HttpBodyReply(eof = true)
        }
        return HttpBodyReply(pending = true)
    }

    /** 关闭在途队列；没有落盘缓存需要清理。 */
    fun close() {
        chunks?.close()
    }

    /** 在途请求体：接收协程写，插件读取时取。 */
    class Live internal constructor(
        private val body: JvmStoredBody,
        private val chunks: Channel<ByteArray>,
    ) {

        /** 追加一块；队列满时挂起接收协程，形成对客户端的背压。 */
        suspend fun append(bytes: ByteArray, size: Int) {
            if (size <= 0) return
            chunks.send(if (size == bytes.size) bytes else bytes.copyOf(size))
        }

        /** 请求体正常收完。 */
        fun finish() {
            chunks.close()
        }

        /** 接收中断（客户端断开 / 超过上限）；插件读取时得到失败。 */
        fun abort(cause: Throwable?) {
            chunks.close(cause)
        }

        fun body(): JvmStoredBody = body
    }

    companion object {

        /** 在途队列最多缓存的块数；满了以后接收协程挂起，把背压传回客户端。 */
        private const val LIVE_QUEUE_CHUNKS = 8

        fun memory(bytes: ByteArray): JvmStoredBody =
            JvmStoredBody(id = null, memory = bytes, chunks = null, length = bytes.size.toLong())

        fun live(id: String, length: Long): Live {
            val chunks = Channel<ByteArray>(LIVE_QUEUE_CHUNKS)
            return Live(JvmStoredBody(id, null, chunks, length), chunks)
        }
    }
}

/**
 * 请求体缓存：小请求体留内存，大请求体在途走有界队列。
 *
 * 与 Native 的 `HostRequestBodies` 对齐：捕获在 Monitoring 阶段完成，
 * 分发时直接复用，请求结束时统一释放。
 */
internal object JvmRequestBodies {

    private val RequestBodyKey = AttributeKey<JvmStoredBody>("keel.jvm.requestBody")

    private val ReaderJobKey = AttributeKey<Job>("keel.jvm.bodyReader")

    /** 小请求体直接随事件载荷下发；超过后改走边收边处理。 */
    private const val SMALL_BODY_LIMIT = 64 * 1024

    /** 单次请求体硬上限：1 GiB。 */
    private const val MAX_BODY_BYTES = 1024L * 1024 * 1024

    /** 单次网络读取的块大小。 */
    private const val LIVE_CHUNK_BYTES = 64 * 1024

    /** 接收协程的作用域：每个请求一个 Job，释放时取消。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val nextId = AtomicLong(1)

    private val bodies = ConcurrentHashMap<String, JvmStoredBody>()

    /** 请求体超过硬上限；在 Monitoring 阶段直接回 413。 */
    private class BodyTooLarge : Exception()

    /** 接上请求体；超过硬上限时回 413 并返回 null。 */
    suspend fun capture(call: ApplicationCall, method: String): JvmStoredBody? {
        val body = try {
            call.read(method)
        } catch (_: BodyTooLarge) {
            call.respondText("请求体超过上限", status = HttpStatusCode.PayloadTooLarge)
            return null
        }
        call.attributes.put(RequestBodyKey, body)
        return body
    }

    fun get(call: ApplicationCall): JvmStoredBody? = call.attributes.getOrNull(RequestBodyKey)

    /** 内存请求体；不进入注册表，分块读取返回 EOF。 */
    fun memory(bytes: ByteArray): JvmStoredBody = JvmStoredBody.memory(bytes)

    /** 按 [id] 读取下一块；[pluginId] 必须是请求的目标插件。 */
    fun read(pluginId: Long, id: String): HttpBodyReply {
        val body = bodies[id] ?: throw IllegalArgumentException("请求体不存在或已释放：$id")
        return body.read(pluginId)
    }

    fun release(call: ApplicationCall) {
        call.attributes.getOrNull(ReaderJobKey)?.cancel()
        val body = call.attributes.getOrNull(RequestBodyKey) ?: return
        body.id?.let { bodies.remove(it) }
        body.close()
    }

    /**
     * 必须按字节读：WebDAV 的 PUT 是二进制，`receiveText()` 会按 UTF-8 解码把内容弄坏。
     * 走 `receiveChannel()` 而不是 `receive<ByteArray>()`：后者在空 body 的 OPTIONS
     * 上会让 Ktor 的转换器解空指针。
     */
    private suspend fun ApplicationCall.read(method: String): JvmStoredBody {
        if (method.equals("GET", ignoreCase = true) || method.equals("HEAD", ignoreCase = true)) {
            return JvmStoredBody.memory(ByteArray(0))
        }
        val contentLength = request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: -1
        if (contentLength > MAX_BODY_BYTES) throw BodyTooLarge()
        if (contentLength == 0L) return JvmStoredBody.memory(ByteArray(0))

        val channel = receiveChannel()
        if (contentLength in 1L..SMALL_BODY_LIMIT.toLong()) {
            return JvmStoredBody.memory(channel.readRemaining(contentLength).readByteArray())
        }

        // 大请求体 / 分块传输：先把句柄交出去，接收在后台继续
        val id = "b" + nextId.getAndIncrement().toString(16)
        val live = JvmStoredBody.live(id, contentLength)
        bodies[id] = live.body()
        attributes.put(ReaderJobKey, scope.launch { pumpBody(channel, live) })
        return live.body()
    }

    /** 把网络通道里的块搬进在途队列；队列满时挂起，形成背压。 */
    private suspend fun pumpBody(channel: ByteReadChannel, live: JvmStoredBody.Live) {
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
            if (t !is CancellationException && t !is kotlinx.coroutines.channels.ClosedSendChannelException) {
                Log.warn("请求体接收中断：${t.message}", tag = "Http")
            }
        }
    }
}
