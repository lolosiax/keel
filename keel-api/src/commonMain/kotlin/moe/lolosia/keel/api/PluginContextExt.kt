package moe.lolosia.keel.api

import kotlinx.coroutines.withContext
import moe.lolosia.keel.api.host.HostSeries
import moe.lolosia.keel.api.host.HostStatsSnapshot
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.service.ServiceWire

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

/** 读取 Host 运行时统计快照。 */
suspend fun PluginContext.hostStats(): HostStatsSnapshot =
    ServiceWire.decode(
        HostStatsSnapshot.serializer(),
        host.requestAsync(HostSubjects.STATS_SNAPSHOT, ByteArray(0)),
    )

/** 读取 Host 时间序列；[range] 支持 `30m` / `1h` / `6h` / `24h`。 */
suspend fun PluginContext.hostSeries(range: String = "1h"): HostSeries =
    ServiceWire.decode(
        HostSeries.serializer(),
        host.requestAsync(HostSubjects.STATS_SERIES, range.encodeToByteArray()),
    )
