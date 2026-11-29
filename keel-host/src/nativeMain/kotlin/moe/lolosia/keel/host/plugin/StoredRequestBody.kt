package moe.lolosia.keel.host.plugin

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import moe.lolosia.keel.api.host.HttpBodyReply
import platform.posix.FILE
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.remove

/**
 * 一次 HTTP 请求体在 Host 侧的存放方式。
 *
 * - 小请求体留在 [memory]，随 `HttpRouteRequest` 一次性交给插件；
 * - 大请求体若已完整落盘，则 [id] 非空、[path] 指向缓存文件，按块读取；
 * - 大请求体仍在上传时走 [chunks]：Ktor 侧一边收一边投进有界队列，
 *   插件经 `HostSubjects.HTTP_BODY` 拉到就返回数据，暂时没有就回 `pending`。
 */
internal class StoredRequestBody private constructor(
    val id: String?,
    private val memory: ByteArray?,
    private val path: String?,
    private val chunks: Channel<ByteArray>?,
    val length: Long,
) {

    private var owner: ULong? = null
    private var offset: Long = 0
    private var file: CPointer<FILE>? = null

    /** 是否走分块读取。 */
    val streaming: Boolean get() = id != null

    fun memoryBytes(): ByteArray = memory ?: ByteArray(0)

    /**
     * 读取下一块；只有分块请求体需要调用。
     *
     * 首次读取会绑定 [pluginId]，之后不允许其它插件读取同一请求体。
     * 在途请求体没有可用数据时返回 `pending`，插件稍后重试，不阻塞事件泵线程。
     */
    @OptIn(ExperimentalForeignApi::class)
    fun read(pluginId: ULong, maxBytes: Int): HttpBodyReply {
        val streamId = id ?: return HttpBodyReply(eof = true)
        val current = owner
        if (current == null) {
            owner = pluginId
        } else {
            require(current == pluginId) {
                "请求体 $streamId 属于插件 $current，不能被 $pluginId 读取"
            }
        }

        val live = chunks
        if (live != null) return readLive(live)
        if (offset >= length) return HttpBodyReply(eof = true)

        val inMemory = memory
        if (inMemory != null) {
            val end = minOf(inMemory.size.toLong(), offset + maxBytes).toInt()
            val bytes = inMemory.copyOfRange(offset.toInt(), end)
            offset = end.toLong()
            return HttpBodyReply(bytes, eof = offset >= length)
        }

        val handle = file ?: run {
            val opened = fopen(path!!, "rb") ?: throw IllegalStateException("无法读取请求体缓存：$path")
            file = opened
            opened
        }
        val wanted = minOf(maxBytes.toLong(), length - offset).toInt()
        val buffer = ByteArray(wanted)
        val read = buffer.usePinned {
            fread(it.addressOf(0), 1uL, buffer.size.toULong(), handle).toInt()
        }
        if (read <= 0) return HttpBodyReply(eof = true)
        offset += read
        return HttpBodyReply(buffer.copyOf(read), eof = offset >= length)
    }

    /** 在途请求体：有数据就给一块，没数据回 `pending`，收完回 `eof`。 */
    private fun readLive(live: Channel<ByteArray>): HttpBodyReply {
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

    /** 关闭文件句柄与在途队列，并删除落盘缓存。 */
    fun close() {
        file?.let { fclose(it) }
        file = null
        path?.let { remove(it) }
        chunks?.close()
    }

    companion object {
        fun memory(bytes: ByteArray): StoredRequestBody =
            StoredRequestBody(id = null, memory = bytes, path = null, chunks = null, length = bytes.size.toLong())

        fun spooled(id: String, path: String, length: Long): StoredRequestBody =
            StoredRequestBody(id, null, path, null, length)

        fun live(id: String, length: Long, chunks: Channel<ByteArray>): StoredRequestBody =
            StoredRequestBody(id, null, null, chunks, length)
    }
}
