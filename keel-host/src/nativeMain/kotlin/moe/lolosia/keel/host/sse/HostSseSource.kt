package moe.lolosia.keel.host.sse

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 一条 SSE 连接的帧队列。
 *
 * 业务侧只 [send]（不等待、队列满就丢），写响应的协程按序 [consume]；
 * 两者通过 Channel 解耦，所以写通道永远只有一个写者，不需要加锁。
 *
 * @property sseId 握手阶段分配的连接标识
 */
internal class HostSseSource(val sseId: String) {

    /** 一帧 SSE 数据；[data] 已经是 JSON 文本（没有载荷时是 `null`）。 */
    data class Frame(val event: String, val data: String, val retry: Int)

    private val channel = Channel<Frame>(QUEUE_CAPACITY)

    /** 投递一帧；连接已关闭或队列满时静默丢弃，不反压业务协程。 */
    fun send(event: String, data: String? = null, retry: Int = RETRY_MS) {
        channel.trySend(Frame(event, data ?: "null", retry))
    }

    /** 关闭队列；关闭后已排队的帧仍会被 [consume] 取完。 */
    fun close() {
        channel.close()
    }

    /**
     * 按序消费队列：[block] 处理每帧；空闲满 [heartbeatIntervalMs] 调一次 [onHeartbeat]。
     *
     * @param onHeartbeat 写注释帧保活，避免中间设备掐断空闲连接
     * @param block 帧处理器；抛异常即结束消费（由调用方收尾）
     */
    suspend fun consume(
        heartbeatIntervalMs: Long,
        onHeartbeat: suspend () -> Unit,
        block: suspend (Frame) -> Unit,
    ) {
        while (true) {
            val frame = try {
                withTimeoutOrNull(heartbeatIntervalMs) { channel.receive() }
            } catch (_: ClosedReceiveChannelException) {
                return
            }
            if (frame == null) onHeartbeat() else block(frame)
        }
    }

    companion object {
        /** 帧队列容量：满了就丢帧，避免慢客户端拖住业务协程。 */
        private const val QUEUE_CAPACITY: Int = 64

        /** 告诉浏览器断线后重连的间隔。 */
        private const val RETRY_MS: Int = 3000
    }
}
