package moe.lolosia.keel.api.worker

import kotlin.concurrent.Volatile
import kotlin.time.TimeSource
import kotlinx.cinterop.CPointer
import kotlinx.coroutines.launch
import moe.lolosia.keel.abi.c.*
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.Scheduler
import moe.lolosia.keel.api.TaskHandle

/** 一轮 TIMER 最多执行的协程续体数。 */
private const val MAX_PENDING_PER_TICK = 1000

/**
 * 插件定时器。
 *
 * 没有独立线程：C 侧泵线程没有事件时按最近截止时间超时唤醒，投 `KEEL_SUBJECT_TIMER`，
 * 再由 [tick] 在 Worker 线程上取出到期任务。
 *
 * 线程模型：
 * - `dispatch` / `schedule` 可以从任意插件线程调用（`withContext(worker)`、`ctx.scheduler`），
 *   任务表与续体队列用 C 侧互斥量保护；
 * - 到期后的用户任务投到 [WorkerScope]（compute）执行，长任务不再卡住事件泵；
 * - [scheduleOnWorker] 是协程 `delay` / `withTimeout` 的专用入口，续体必须留在 Worker 上。
 */
internal object WorkerScheduler : Scheduler {

    private class Job(
        val period: Long,
        var nextAt: Long,
        val onWorker: Boolean,
        val block: () -> Unit,
    ) : TaskHandle {

        @Volatile
        override var cancelled: Boolean = false

        override fun cancel() {
            cancelled = true
        }
    }

    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建调度器互斥量失败")

    private var origin = TimeSource.Monotonic.markNow()
    private val jobs = mutableListOf<Job>()

    /** 协程续体：由 [dispatch] 入队，[tick] 在 Worker 线程上排空。 */
    private val pending = ArrayDeque<() -> Unit>()

    /** 插件启动 / 关闭时清空任务表、协程队列与 C 侧定时。 */
    fun reset() {
        lock.withNativeLock {
            origin = TimeSource.Monotonic.markNow()
            jobs.clear()
            pending.clear()
        }
        keel_plugin_set_wakeup(-1L)
    }

    /** 从 [WorkerDispatcher] 投一个协程续体；下一次 TIMER 事件执行。 */
    fun dispatch(task: () -> Unit) {
        lock.withNativeLock { pending.addLast(task) }
        arm()
    }

    override fun schedule(delayMillis: Long, periodMillis: Long, task: () -> Unit): TaskHandle =
        add(delayMillis, periodMillis, onWorker = false, block = task)

    /**
     * 协程 `delay` / `withTimeout` 的定时：续体必须在 Worker 线程上恢复，不能投到 scope。
     */
    internal fun scheduleOnWorker(delayMillis: Long, task: () -> Unit): TaskHandle =
        add(delayMillis, 0, onWorker = true, block = task)

    private fun add(delayMillis: Long, periodMillis: Long, onWorker: Boolean, block: () -> Unit): TaskHandle {
        val job = lock.withNativeLock {
            Job(
                period = periodMillis.coerceAtLeast(0),
                nextAt = nowMs() + delayMillis.coerceAtLeast(0),
                onWorker = onWorker,
                block = block,
            ).also { jobs += it }
        }
        arm()
        return job
    }

    /** 泵线程的 TIMER 事件入口：先排空协程续体，再跑到期任务并重新定时。 */
    fun tick() {
        runPending()

        val now = nowMs()
        val due = lock.withNativeLock {
            jobs.filter { !it.cancelled && it.nextAt <= now }.toList()
        }
        due.forEach { job ->
            if (job.cancelled) return@forEach

            if (job.onWorker) {
                runTask(job)
            } else {
                // 用户定时任务放到插件级 scope：长任务不阻塞事件泵
                WorkerScope.launch { runTask(job) }
            }

            if (job.cancelled) return@forEach
            lock.withNativeLock {
                if (job.period > 0) {
                    job.nextAt = nextDue(job.nextAt, job.period, now)
                } else {
                    job.cancelled = true
                }
            }
        }
        lock.withNativeLock { jobs.removeAll { it.cancelled } }
        arm()
    }

    private fun runTask(job: Job) {
        try {
            job.block()
        } catch (e: Throwable) {
            Log.error("调度任务失败", cause = e)
        }
    }

    private fun nextDue(previous: Long, period: Long, now: Long): Long {
        val next = previous + period
        // 落后超过一个周期时跳过积压，避免恢复后补跑风暴
        return if (next <= now) now + period else next
    }

    /** 一轮最多执行这么多续体，避免一个死循环的协程把事件泵卡住。 */
    private fun runPending() {
        var budget = MAX_PENDING_PER_TICK
        while (budget-- > 0) {
            val task = lock.withNativeLock { pending.removeFirstOrNull() } ?: return
            try {
                task()
            } catch (e: Throwable) {
                Log.error("协程任务失败", cause = e)
            }
        }
    }

    private fun arm() {
        val (hasPending, nearest) = lock.withNativeLock {
            pending.isNotEmpty() to jobs.asSequence().filterNot { it.cancelled }.minOfOrNull { it.nextAt }
        }
        // 有待执行的续体就立刻要一次 TIMER，不必等定时任务
        if (hasPending) {
            keel_plugin_set_wakeup(0L)
            return
        }
        if (nearest == null) {
            keel_plugin_set_wakeup(-1L)
        } else {
            keel_plugin_set_wakeup((nearest - nowMs()).coerceAtLeast(0))
        }
    }

    private fun nowMs(): Long = origin.elapsedNow().inWholeMilliseconds
}
