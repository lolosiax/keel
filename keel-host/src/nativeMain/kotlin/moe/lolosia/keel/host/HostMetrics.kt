package moe.lolosia.keel.host

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.lolosia.keel.host.capability.DbPoolStats
import moe.lolosia.keel.host.capability.HostCapabilities
import moe.lolosia.keel.host.sse.HostSse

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
 * [HostRuntime] 周期性广播成 SSE `metric` 事件。日志走 `HostSseLogBridge`。
 */
internal object HostMetrics {

    private val lock = Mutex()
    private val startedAt = currentTimeMillis()

    private var requestsTotal = 0L
    private var requestsInFlight = 0
    private var status2xx = 0L
    private var status3xx = 0L
    private var status4xx = 0L
    private var status5xx = 0L
    private var latencyTotalMicros = 0L
    private var latencyMaxMicros = 0L

    suspend fun requestStarted() {
        lock.withLock {
            requestsTotal++
            requestsInFlight++
        }
    }

    suspend fun requestFinished(status: Int, elapsedMicros: Long) {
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
        }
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
}
