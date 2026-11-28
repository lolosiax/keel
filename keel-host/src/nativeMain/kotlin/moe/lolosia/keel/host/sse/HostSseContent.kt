package moe.lolosia.keel.host.sse

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.utils.io.*

/**
 * 把 [HostSseSource] 的帧队列写成 `text/event-stream` 的响应体。
 *
 * 客户端断开时写失败 → 消费循环结束 → 由 [HostSse] 注销连接。
 * 心跳是 SSE 注释帧（`:` 开头），`EventSource` 会忽略它，作用只是让空闲连接有字节流动。
 */
internal class HostSseContent(private val source: HostSseSource) : OutgoingContent.WriteChannelContent() {

    override val contentType: ContentType = ContentType.Text.EventStream

    override val headers: Headers = headersOf(HttpHeaders.CacheControl, "no-cache")

    /** 帧序号（`id:` 字段）；只有本协程会改，不需要同步。 */
    private var frameId: Int = 0

    override suspend fun writeTo(channel: ByteWriteChannel) {
        try {
            source.consume(HEARTBEAT_INTERVAL_MS, onHeartbeat = { write(channel, HEARTBEAT_FRAME) }) { frame ->
                frameId += 1
                write(
                    channel,
                    "id: $frameId\nevent: ${frame.event}\ndata: ${frame.data}\nretry: ${frame.retry}\n\n",
                )
            }
        } catch (_: Throwable) {
            // 客户端断开、写超时：静默收尾，注销在 finally 里统一做
        } finally {
            HostSse.closed(source.sseId)
            source.close()
        }
    }

    private suspend fun write(channel: ByteWriteChannel, text: String) {
        channel.writeFully(text.encodeToByteArray())
        // 必须 flush：writeFully 只进缓冲，不 flush 到不了 socket（表现为响应挂起、0 字节）
        channel.flush()
    }

    companion object {
        /** 空闲这么久就发一个注释帧。 */
        private const val HEARTBEAT_INTERVAL_MS: Long = 5_000L

        /** SSE 注释帧（客户端忽略）。 */
        private const val HEARTBEAT_FRAME: String = ": heartbeat\n\n"
    }
}
