package moe.lolosia.keel.api

import kotlinx.coroutines.CoroutineDispatcher

/**
 * 插件可用的调度器目录。
 *
 * Kotlin/Native 没有 JVM 的 `Dispatchers.IO`，调度器语义由 Keel 统一约定：
 *
 * | 调度器 | 语义 | 默认 |
 * | --- | --- | --- |
 * | [worker] | 单线程，插件运行时入口；生命周期与 `routes.register` / `materialize` 的合法线程 | 1 |
 * | [compute] | CPU 并行；`ctx.scope` 默认跑在这里 | 1..核数 |
 * | [io] | 有界阻塞池，数据库 / 文件 / 同步 IO | 4..16 |
 *
 * 阻塞调用必须放进 [io]；不要把 `Dispatchers.Default` 当作 IO 使用。
 */
interface KeelDispatchers {

    /** 插件 Worker 线程：ABI 入口线程，只有它满足 WorkerOnly API 的线程亲和。 */
    val worker: CoroutineDispatcher

    /** CPU 并行调度器；纯计算（缩略图、压缩、序列化）放这里。 */
    val compute: CoroutineDispatcher

    /** 有界阻塞调度器；数据库、文件、同步 HTTP 放这里。 */
    val io: CoroutineDispatcher

    /**
     * 当前线程是否是本插件的 Worker 线程。
     *
     * 只用于判断是否需要 [onWorker] 跳线程；不要把它当成「能不能调用 ctx」的依据。
     */
    val onWorkerThread: Boolean
}
