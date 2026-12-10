package moe.lolosia.keel.host

import io.ktor.util.AttributeKey
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.lolosia.keel.api.host.DatabasePoolStats
import moe.lolosia.keel.api.host.HostCount
import moe.lolosia.keel.api.host.HostSeries
import moe.lolosia.keel.api.host.HostStatsSnapshot
import moe.lolosia.keel.api.host.IpCount
import moe.lolosia.keel.api.host.LatencyStats
import moe.lolosia.keel.api.host.OutboundTotals
import moe.lolosia.keel.api.host.RequestTotals
import moe.lolosia.keel.api.host.RouteStats
import moe.lolosia.keel.host.capability.DbPoolStats
import moe.lolosia.keel.host.capability.HostCapabilities
import moe.lolosia.keel.host.plugin.PluginNames
import moe.lolosia.keel.host.sse.HostSse

/** 一次请求的采样上下文；放在 `ApplicationCall.attributes` 里贯穿分发。 */
internal class HostRequestTrace(
    val traceId: String,
    val method: String,
    val path: String,
    val clientIp: String,
    val host: String,
) {
    var pluginId: String? = null
    var routeId: String? = null
    var routeMethod: String? = null
    var routePath: String? = null

    fun route(pluginId: ULong, routeId: String, method: String, path: String) {
        this.pluginId = PluginNames.of(pluginId)
        this.routeId = routeId
        this.routeMethod = method
        this.routePath = path
    }
}

internal val HostRequestTraceKey = AttributeKey<HostRequestTrace>("keel.requestTrace")

/** 一次指标快照；字段与 SSE `metric` 事件的数据对象一致。 */
internal data class HostMetricsSnapshot(
    val uptimeMillis: Long,
    val requestsTotal: Long,
    val requestsInFlight: Int,
    val status2xx: Long,
    val status3xx: Long,
    val status4xx: Long,
    val status5xx: Long,
    val latencyAvgMicros: Long,
    val latencyMaxMicros: Long,
    val sseConnections: Int,
    val database: DbPoolStats?,
)

/**
 * Host 运行时指标。
 *
 * 只做进程内聚合，不引第三方指标库；由 [HostHttp] 的请求拦截器写入，
 * [HostRuntime] 周期性广播成 SSE `metric` 事件；插件通过 `STATS_SNAPSHOT`
 * 拉取同一份聚合结果。日志走 `HostSseLogBridge`。
 */
internal object HostMetrics {

    private val lock = Mutex()
    private val startedAt = currentTimeMillis()

    private var traceSeq = 0L
    private var requestsTotal = 0L
    private var requestsInFlight = 0
    private var status2xx = 0L
    private var status3xx = 0L
    private var status4xx = 0L
    private var status5xx = 0L
    private var latencyTotalMicros = 0L
    private var latencyMaxMicros = 0L

    private var outboundTotal = 0L
    private var outboundInFlight = 0
    private var outbound2xx = 0L
    private var outbound3xx = 0L
    private var outbound4xx = 0L
    private var outbound5xx = 0L
    private var outboundErrors = 0L
    private var outboundBlocked = 0L
    private var outboundLatencyTotalMicros = 0L
    private var outboundLatencyMaxMicros = 0L

    private class RouteAgg(
        val pluginId: String,
        val routeId: String,
        val method: String,
        val path: String,
    ) {
        var count = 0L
        var errors = 0L
        var latencySum = 0L
        var latencyMax = 0L
    }

    private val routeStats = LinkedHashMap<String, RouteAgg>()
    private val ipCounts = LinkedHashMap<String, Long>()
    private val hostCounts = LinkedHashMap<String, Long>()
    private val outboundHostCounts = LinkedHashMap<String, Long>()

    private val series2s = Series(stepMillis = 2_000L, capacity = 1_800)
    private val series60s = Series(stepMillis = 60_000L, capacity = 1_440)

    suspend fun begin(
        method: String,
        path: String,
        clientIp: String,
        host: String,
    ): HostRequestTrace = lock.withLock {
        requestsTotal++
        requestsInFlight++
        HostRequestTrace(
            traceId = "r-${++traceSeq}",
            method = method,
            path = path,
            clientIp = clientIp,
            host = host,
        )
    }

    suspend fun finish(trace: HostRequestTrace, status: Int, elapsedMicros: Long) {
        lock.withLock {
            if (requestsInFlight > 0) requestsInFlight--
            when (status / 100) {
                2 -> status2xx++
                3 -> status3xx++
                4 -> status4xx++
                5 -> status5xx++
            }
            latencyTotalMicros += elapsedMicros
            if (elapsedMicros > latencyMaxMicros) latencyMaxMicros = elapsedMicros

            val pluginId = trace.pluginId
            val routeId = trace.routeId
            if (pluginId != null && routeId != null) {
                val key = "$pluginId/$routeId"
                val agg = routeStats.getOrPut(key) {
                    RouteAgg(
                        pluginId = pluginId,
                        routeId = routeId,
                        method = trace.routeMethod ?: trace.method,
                        path = trace.routePath ?: trace.path,
                    )
                }
                agg.count++
                if (status >= 500) agg.errors++
                agg.latencySum += elapsedMicros
                if (elapsedMicros > agg.latencyMax) agg.latencyMax = elapsedMicros
                if (routeStats.size > ROUTE_LIMIT) routeStats.remove(routeStats.keys.first())
            }

            bump(ipCounts, trace.clientIp, IP_LIMIT)
            bump(hostCounts, trace.host, HOST_LIMIT)

            series2s.add(status, elapsedMicros)
            series60s.add(status, elapsedMicros)
            rollSeries(currentTimeMillis())
        }
    }

    /** 登记一次出站请求；与 [finishOutbound] 成对调用。 */
    suspend fun beginOutbound() {
        lock.withLock {
            outboundTotal++
            outboundInFlight++
        }
    }

    /** 记录一次出站请求的结果；[host] 用于 Top Host 聚合。 */
    suspend fun finishOutbound(
        host: String,
        status: Int,
        elapsedMicros: Long,
        blocked: Boolean,
        error: Boolean,
    ) {
        lock.withLock {
            if (outboundInFlight > 0) outboundInFlight--
            when (status / 100) {
                2 -> outbound2xx++
                3 -> outbound3xx++
                4 -> outbound4xx++
                5 -> outbound5xx++
            }
            if (blocked) outboundBlocked++
            if (error) outboundErrors++
            outboundLatencyTotalMicros += elapsedMicros
            if (elapsedMicros > outboundLatencyMaxMicros) outboundLatencyMaxMicros = elapsedMicros
            bump(outboundHostCounts, host, HOST_LIMIT)
        }
    }

    /** 由 HostRuntime 的周期循环调用，空闲时也推进时间序列。 */
    suspend fun tick() {
        lock.withLock { rollSeries(currentTimeMillis()) }
    }

    suspend fun snapshot(): HostMetricsSnapshot = lock.withLock {
        HostMetricsSnapshot(
            uptimeMillis = currentTimeMillis() - startedAt,
            requestsTotal = requestsTotal,
            requestsInFlight = requestsInFlight,
            status2xx = status2xx,
            status3xx = status3xx,
            status4xx = status4xx,
            status5xx = status5xx,
            latencyAvgMicros = if (requestsTotal > 0) latencyTotalMicros / requestsTotal else 0,
            latencyMaxMicros = latencyMaxMicros,
            sseConnections = HostSse.connectionCountNow(),
            database = HostCapabilities.databaseStats(),
        )
    }

    /** 插件通过 `STATS_SNAPSHOT` 拉取的只读快照。 */
    suspend fun statsSnapshot(): HostStatsSnapshot = lock.withLock {
        HostStatsSnapshot(
            startedAtMs = startedAt,
            uptimeMs = currentTimeMillis() - startedAt,
            requests = RequestTotals(
                total = requestsTotal,
                inFlight = requestsInFlight,
                status2xx = status2xx,
                status3xx = status3xx,
                status4xx = status4xx,
                status5xx = status5xx,
            ),
            latency = LatencyStats(
                avgMicros = if (requestsTotal > 0) latencyTotalMicros / requestsTotal else 0,
                maxMicros = latencyMaxMicros,
            ),
            routes = routeStats.values
                .sortedByDescending { it.count }
                .take(ROUTE_SNAPSHOT_LIMIT)
                .map {
                    RouteStats(
                        pluginId = it.pluginId,
                        routeId = it.routeId,
                        method = it.method,
                        path = it.path,
                        count = it.count,
                        errors = it.errors,
                        avgMicros = if (it.count > 0) it.latencySum / it.count else 0,
                        maxMicros = it.latencyMax,
                    )
                },
            topIps = ipCounts.entries
                .sortedByDescending { it.value }
                .take(TOP_LIMIT)
                .map { IpCount(it.key, it.value) },
            topHosts = hostCounts.entries
                .sortedByDescending { it.value }
                .take(TOP_LIMIT)
                .map { HostCount(it.key, it.value) },
            sseConnections = HostSse.connectionCountNow(),
            database = HostCapabilities.databaseStats()?.let {
                DatabasePoolStats(
                    maxConnections = it.maxConnections,
                    openConnections = it.openConnections,
                    inUse = it.inUse,
                    totalConnections = it.totalConnections,
                    reconnects = it.reconnects,
                    waitTimeouts = it.waitTimeouts,
                )
            },
            outbound = OutboundTotals(
                total = outboundTotal,
                inFlight = outboundInFlight,
                status2xx = outbound2xx,
                status3xx = outbound3xx,
                status4xx = outbound4xx,
                status5xx = outbound5xx,
                errors = outboundErrors,
                blocked = outboundBlocked,
                avgMicros = if (outboundTotal > 0) outboundLatencyTotalMicros / outboundTotal else 0,
                maxMicros = outboundLatencyMaxMicros,
            ),
            outboundHosts = outboundHostCounts.entries
                .sortedByDescending { it.value }
                .take(TOP_LIMIT)
                .map { HostCount(it.key, it.value) },
        )
    }

    /** 插件通过 `STATS_SERIES` 拉取的曲线；超过 1 小时用 60 秒粒度。 */
    suspend fun series(range: String): HostSeries = lock.withLock {
        when (range) {
            "30m" -> series2s.snapshot(stepSeconds = 2, window = 900)
            "6h" -> series60s.snapshot(stepSeconds = 60, window = 360)
            "24h" -> series60s.snapshot(stepSeconds = 60, window = 1_440)
            else -> series2s.snapshot(stepSeconds = 2, window = 1_800)
        }
    }

    private fun rollSeries(now: Long) {
        val sse = HostSse.connectionCountNow()
        series2s.roll(now, requestsInFlight, sse)
        series60s.roll(now, requestsInFlight, sse)
    }

    private fun bump(map: LinkedHashMap<String, Long>, key: String, limit: Int) {
        if (key.isBlank()) return
        map[key] = (map[key] ?: 0L) + 1L
        while (map.size > limit) map.remove(map.keys.first())
    }

    /**
     * 固定容量的时间序列；只在 [HostMetrics.lock] 内访问。
     *
     * 每个 step 没请求也会 push 一条 0 值，保证曲线的时间轴连续。
     */
    private class Series(
        private val stepMillis: Long,
        private val capacity: Int,
    ) {
        private val requests = LongArray(capacity)
        private val errors = LongArray(capacity)
        private val latencySum = LongArray(capacity)
        private val latencyCount = LongArray(capacity)
        private val inFlight = IntArray(capacity)
        private val sse = IntArray(capacity)

        private var head = 0
        private var size = 0
        private var lastAt = 0L

        private var currentRequests = 0L
        private var currentErrors = 0L
        private var currentLatencySum = 0L
        private var currentLatencyCount = 0L

        fun add(status: Int, elapsedMicros: Long) {
            currentRequests++
            if (status >= 500) currentErrors++
            currentLatencySum += elapsedMicros
            currentLatencyCount++
        }

        fun roll(now: Long, inFlightNow: Int, sseNow: Int) {
            if (lastAt == 0L) {
                lastAt = now
                return
            }
            var guard = capacity
            while (now - lastAt >= stepMillis && guard-- > 0) {
                requests[head] = currentRequests
                errors[head] = currentErrors
                latencySum[head] = currentLatencySum
                latencyCount[head] = currentLatencyCount
                inFlight[head] = inFlightNow
                sse[head] = sseNow
                head = (head + 1) % capacity
                if (size < capacity) size++
                currentRequests = 0L
                currentErrors = 0L
                currentLatencySum = 0L
                currentLatencyCount = 0L
                lastAt += stepMillis
            }
        }

        fun snapshot(stepSeconds: Int, window: Int): HostSeries {
            if (size <= 0) return HostSeries(stepSeconds)
            val count = minOf(size, window)
            val orderStart = if (size < capacity) 0 else head
            val from = size - count
            val requestList = ArrayList<Long>(count)
            val errorList = ArrayList<Long>(count)
            val latencyList = ArrayList<Long>(count)
            val inFlightList = ArrayList<Int>(count)
            val sseList = ArrayList<Int>(count)
            for (index in 0 until count) {
                val slot = (orderStart + from + index) % capacity
                requestList += requests[slot]
                errorList += errors[slot]
                val samples = latencyCount[slot]
                latencyList += if (samples > 0) latencySum[slot] / samples else 0L
                inFlightList += inFlight[slot]
                sseList += sse[slot]
            }
            return HostSeries(
                stepSeconds = stepSeconds,
                requests = requestList,
                errors = errorList,
                avgLatencyMicros = latencyList,
                inFlight = inFlightList,
                sseConnections = sseList,
            )
        }
    }

    /** 手工拼 JSON：指标字段固定，没必要为一个快照引入序列化器。 */
    fun toJson(snapshot: HostMetricsSnapshot): String = buildString {
        append('{')
        append("\"uptimeMs\":").append(snapshot.uptimeMillis).append(',')
        append("\"requests\":{")
        append("\"total\":").append(snapshot.requestsTotal).append(',')
        append("\"inFlight\":").append(snapshot.requestsInFlight).append(',')
        append("\"status2xx\":").append(snapshot.status2xx).append(',')
        append("\"status3xx\":").append(snapshot.status3xx).append(',')
        append("\"status4xx\":").append(snapshot.status4xx).append(',')
        append("\"status5xx\":").append(snapshot.status5xx)
        append("},")
        append("\"latency\":{")
        append("\"avgMicros\":").append(snapshot.latencyAvgMicros).append(',')
        append("\"maxMicros\":").append(snapshot.latencyMaxMicros)
        append("},")
        append("\"sseConnections\":").append(snapshot.sseConnections)
        snapshot.database?.let { database ->
            append(",\"database\":{")
            append("\"maxConnections\":").append(database.maxConnections).append(',')
            append("\"openConnections\":").append(database.openConnections).append(',')
            append("\"inUse\":").append(database.inUse).append(',')
            append("\"totalConnections\":").append(database.totalConnections).append(',')
            append("\"reconnects\":").append(database.reconnects).append(',')
            append("\"waitTimeouts\":").append(database.waitTimeouts)
            append('}')
        }
        append('}')
    }

    private const val ROUTE_LIMIT = 256
    private const val ROUTE_SNAPSHOT_LIMIT = 50
    private const val IP_LIMIT = 1_024
    private const val HOST_LIMIT = 256
    private const val TOP_LIMIT = 20
}
