@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package moe.lolosia.keel.api.worker

import kotlinx.cinterop.CPointer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicLong
import moe.lolosia.keel.abi.c.*

/**
 * 插件侧反向请求的等待表。
 *
 * 反向请求不再要求调用方在 Worker 线程上：任意线程把请求投给 Host 后，在这里登记
 * 一个 `correlation → 信号通道`；Worker 泵收到同 correlation 的 COMPLETE 时投递应答，
 * 收到链路心跳时投递存活信号，调用方在自己原来的调度器上恢复。
 *
 * 表本身跨线程访问，用 C 侧互斥量保护；`await()` / `withContext` 负责把 continuation
 * 恢复到调用方的 `ContinuationInterceptor`，因此不需要「线程 → 调度器」映射。
 *
 * 停用时 [cancelAll] 让所有在途请求以 [CancellationException] 结束，避免业务协程永久挂起。
 */
internal object WorkerBroker {

    /** 一次等待可能收到的信号。 */
    sealed interface Signal {

        /** 业务回包。 */
        class Reply(val status: Int, val payload: ByteArray) : Signal

        /** 链路心跳：对端还活着，重置静默计时。 */
        object Alive : Signal

        /** 调用被控制面中止（RST）。 */
        class Aborted(val cause: Throwable) : Signal
    }

    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建 broker 互斥量失败")

    private val counter = AtomicLong(0L)

    private val pending = mutableMapOf<ULong, Channel<Signal>>()

    /** 插件自己的 correlation 源；与 Host 的 correlation 空间互不影响。 */
    fun nextCorrelation(): ULong = counter.addAndFetch(1L).toULong()

    /** 登记一个等待通道；调用方退出时必须 [discard]。 */
    fun open(correlation: ULong): Channel<Signal> {
        val channel = Channel<Signal>(Channel.UNLIMITED)
        lock.withNativeLock { pending[correlation] = channel }
        return channel
    }

    /** 放弃等待（完成 / 超时 / 取消）；晚到的信号会被丢弃。 */
    fun discard(correlation: ULong) {
        lock.withNativeLock { pending.remove(correlation) }
    }

    /**
     * Worker 泵收到 COMPLETE 时调用。
     *
     * @return true 表示这条回包属于某个在途请求（已交给等待方）
     */
    fun complete(correlation: ULong, status: Int, payload: ByteArray): Boolean {
        val channel = lock.withNativeLock { pending[correlation] } ?: return false
        channel.trySend(Signal.Reply(status, payload))
        return true
    }

    /** 收到心跳应答：重置等待方的静默计时。 */
    fun heartbeat(correlation: ULong): Boolean {
        val channel = lock.withNativeLock { pending[correlation] } ?: return false
        return channel.trySend(Signal.Alive).isSuccess
    }

    /** 控制面中止：让等待方抛出 [cause]。 */
    fun abort(correlation: ULong, cause: Throwable): Boolean {
        val channel = lock.withNativeLock { pending[correlation] } ?: return false
        return channel.trySend(Signal.Aborted(cause)).isSuccess
    }

    /** 插件停用：让所有等待方立即结束，而不是等各自的静默阈值。 */
    fun cancelAll() {
        val all = lock.withNativeLock {
            val snapshot = pending.values.toList()
            pending.clear()
            snapshot
        }
        all.forEach { channel ->
            channel.trySend(
                Signal.Aborted(CancellationException("插件已停用，反向请求被取消"))
            )
        }
    }
}
