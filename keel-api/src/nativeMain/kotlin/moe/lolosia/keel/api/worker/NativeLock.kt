package moe.lolosia.keel.api.worker

import kotlinx.cinterop.CPointer
import moe.lolosia.keel.abi.c.*

/**
 * 用 C 侧互斥量保护跨线程状态。
 *
 * 插件里需要跨线程共享的可变状态（broker 的 pending 表、调度器队列、配置快照）
 * 统一走这里：C 实现是 pure C、带 hidden visibility，不会进入任何 Kotlin 运行时，
 * 也不依赖 `kotlinx-coroutines` 的 suspend 锁。
 */
internal fun <T> CPointer<KeelLock>.withNativeLock(block: () -> T): T {
    keel_lock_acquire(this)
    try {
        return block()
    } finally {
        keel_lock_release(this)
    }
}
