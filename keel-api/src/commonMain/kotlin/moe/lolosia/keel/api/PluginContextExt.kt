package moe.lolosia.keel.api

import kotlinx.coroutines.withContext

/**
 * 在插件 Worker 线程上执行 [block]。
 *
 * 只有 WorkerOnly API（`ctx.routes.register`、`ctx.materialize`、生命周期操作）
 * 和需要重入事件泵的同步调用需要它；其余 `ctx.*` 可直接在任意插件线程调用。
 *
 * 已经在 Worker 上时直接执行，不产生 hop。
 */
suspend fun <T> PluginContext.onWorker(block: suspend PluginContext.() -> T): T =
    if (dispatchers.onWorkerThread) block()
    else withContext(dispatchers.worker) { block() }
