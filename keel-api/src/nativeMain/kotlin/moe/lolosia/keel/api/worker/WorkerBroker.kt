@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package moe.lolosia.keel.api.worker

import kotlinx.cinterop.CPointer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.atomics.AtomicLong
import moe.lolosia.keel.abi.c.*

/**
 * 插件侧反向请求的等待表。
 *
 * 反向请求不再要求调用方在 Worker 线程上：任意线程把请求投给 Host 后，在这里登记
 * 一个 `correlation → CompletableDeferred`；Worker 泵收到同 correlation 的 COMPLETE 时
 * 完成它，调用方在自己原来的调度器上恢复。
 *
 * 表本身跨线程访问，用 C 侧互斥量保护；`await()` / `withContext` 负责把 continuation
 * 恢复到调用方的 `ContinuationInterceptor`，因此不需要「线程 → 调度器」映射。
 *
 * 停用时 [cancelAll] 让所有在途请求以 [CancellationException] 结束，避免业务协程永久挂起。
 */
internal object WorkerBroker {

    /** 一次 Host 回包；[payload] 已经从事件里复制出来。 */
    class Reply(val status: Int, val payload: ByteArray)

    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建 broker 互斥量失败")

    private val counter = AtomicLong(0L)

    private val pending = mutableMapOf<ULong, CompletableDeferred<Reply>>()

    /** 插件自己的 correlation 源；与 Host 的 correlation 空间互不影响。 */
    fun nextCorrelation(): ULong = counter.addAndFetch(1L).toULong()

    fun register(correlation: ULong, deferred: CompletableDeferred<Reply>) {
        lock.withNativeLock { pending[correlation] = deferred }
    }

    /** 放弃等待（超时 / 取消）；晚到的回包会被 [complete] 丢弃。 */
    fun discard(correlation: ULong) {
        lock.withNativeLock { pending.remove(correlation) }
    }

    /**
     * Worker 泵收到 COMPLETE 时调用。
     *
     * @return true 表示这条回包属于某个在途请求（已交给等待方）
     */
    fun complete(correlation: ULong, status: Int, payload: ByteArray): Boolean {
        val deferred = lock.withNativeLock { pending.remove(correlation) } ?: return false
        deferred.complete(Reply(status, payload))
        return true
    }

    /** 插件停用：让所有等待方立即结束，而不是等各自的超时。 */
    fun cancelAll() {
        val all = lock.withNativeLock {
            val snapshot = pending.values.toList()
            pending.clear()
            snapshot
        }
        all.forEach { deferred ->
            deferred.completeExceptionally(CancellationException("插件已停用，反向请求被取消"))
        }
    }
}
