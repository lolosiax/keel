package moe.lolosia.keel.api.host

import kotlinx.serialization.Serializable

/**
 * Host 运行时统计快照。
 *
 * 只读聚合：请求总数 / 状态码 / 延迟、路由维度、Top IP / Host、SSE 连接与数据库池。
 * CPU / 内存 / 磁盘仍由插件自己的采样器读取，不在这里。
 */
@Serializable
data class HostStatsSnapshot(
    val startedAtMs: Long,
    val uptimeMs: Long,
    val requests: RequestTotals = RequestTotals(),
    val latency: LatencyStats = LatencyStats(),
    val routes: List<RouteStats> = emptyList(),
    val topIps: List<IpCount> = emptyList(),
    val topHosts: List<HostCount> = emptyList(),
    val sseConnections: Int = 0,
    val database: DatabasePoolStats? = null,
    val plugins: List<PluginStats> = emptyList(),
    val scripts: List<ScriptStats> = emptyList(),
    val outbound: OutboundTotals = OutboundTotals(),
    val outboundHosts: List<HostCount> = emptyList(),
)

@Serializable
data class RequestTotals(
    val total: Long = 0L,
    val inFlight: Int = 0,
    val status2xx: Long = 0L,
    val status3xx: Long = 0L,
    val status4xx: Long = 0L,
    val status5xx: Long = 0L,
)

@Serializable
data class LatencyStats(
    val avgMicros: Long = 0L,
    val maxMicros: Long = 0L,
)

@Serializable
data class RouteStats(
    val pluginId: String,
    val routeId: String,
    val method: String,
    val path: String,
    val count: Long = 0L,
    val errors: Long = 0L,
    val avgMicros: Long = 0L,
    val maxMicros: Long = 0L,
)

@Serializable
data class IpCount(val ip: String, val hits: Long)

@Serializable
data class HostCount(val host: String, val hits: Long)

@Serializable
data class DatabasePoolStats(
    val maxConnections: Int = 0,
    val openConnections: Int = 0,
    val inUse: Int = 0,
    val totalConnections: Long = 0L,
    val reconnects: Long = 0L,
    val waitTimeouts: Long = 0L,
)

/** 插件本地指标的占位；P1 的 `METRICS_COLLECT` 落地后填充。 */
@Serializable
data class PluginStats(
    val id: String,
    val metrics: Map<String, Double> = emptyMap(),
)

/** 脚本调用指标的占位；P2 的 `ctx.scripts` 落地后填充。 */
@Serializable
data class ScriptStats(
    val owner: String,
    val name: String,
    val invocations: Long = 0L,
    val errors: Long = 0L,
    val timeouts: Long = 0L,
    val avgMicros: Long = 0L,
)

/**
 * Host 时间序列。
 *
 * [stepSeconds] 为 2 或 60；数组按时间从旧到新，长度不超过对应窗口。
 * 字段为空表示该窗口没有采样。
 */
@Serializable
data class HostSeries(
    val stepSeconds: Int,
    val requests: List<Long> = emptyList(),
    val errors: List<Long> = emptyList(),
    val avgLatencyMicros: List<Long> = emptyList(),
    val inFlight: List<Int> = emptyList(),
    val sseConnections: List<Int> = emptyList(),
)
