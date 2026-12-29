package moe.lolosia.keel.host.jvm

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import moe.lolosia.keel.api.host.HostCount
import moe.lolosia.keel.api.host.HostStatsSnapshot
import moe.lolosia.keel.api.host.IpCount
import moe.lolosia.keel.api.host.LatencyStats
import moe.lolosia.keel.api.host.OutboundTotals
import moe.lolosia.keel.api.host.RequestTotals
import moe.lolosia.keel.host.sse.HostSse

/**
 * JVM 调试 Host 的运行期统计。
 *
 * 只记录聚合量（请求 / 状态码 / 延迟 / Top IP / 出站），与 Native `HostMetrics`
 * 的 `HostStatsSnapshot` 字段对齐；路由维度、脚本与数据库池留空（JVM 回路没有这些能力）。
 */
internal object JvmMetrics {

    private val startedAt = System.currentTimeMillis()

    private val requests = AtomicLong()
    private val inFlight = AtomicInteger()
    private val status2xx = AtomicLong()
    private val status3xx = AtomicLong()
    private val status4xx = AtomicLong()
    private val status5xx = AtomicLong()
    private val latencySum = AtomicLong()
    private val latencyMax = AtomicLong()

    private val ips = ConcurrentHashMap<String, AtomicLong>()

    private val outTotal = AtomicLong()
    private val outInFlight = AtomicInteger()
    private val out2xx = AtomicLong()
    private val out3xx = AtomicLong()
    private val out4xx = AtomicLong()
    private val out5xx = AtomicLong()
    private val outErrors = AtomicLong()
    private val outBlocked = AtomicLong()
    private val outLatencySum = AtomicLong()
    private val outLatencyMax = AtomicLong()
    private val outHosts = ConcurrentHashMap<String, AtomicLong>()

    fun beginRequest() {
        requests.incrementAndGet()
        inFlight.incrementAndGet()
    }

    fun finishRequest(status: Int, micros: Long, remote: String?) {
        inFlight.decrementAndGet()
        when {
            status in 200..299 -> status2xx.incrementAndGet()
            status in 300..399 -> status3xx.incrementAndGet()
            status in 400..499 -> status4xx.incrementAndGet()
            status >= 500 -> status5xx.incrementAndGet()
        }
        if (micros > 0) {
            latencySum.addAndGet(micros)
            latencyMax.accumulateAndGet(micros) { a, b -> if (a > b) a else b }
        }
        if (!remote.isNullOrBlank()) ips.getOrPut(remote) { AtomicLong() }.incrementAndGet()
    }

    fun beginOutbound() {
        outTotal.incrementAndGet()
        outInFlight.incrementAndGet()
    }

    fun finishOutbound(host: String?, status: Int, micros: Long, blocked: Boolean, error: Boolean) {
        outInFlight.decrementAndGet()
        when {
            status in 200..299 -> out2xx.incrementAndGet()
            status in 300..399 -> out3xx.incrementAndGet()
            status in 400..499 -> out4xx.incrementAndGet()
            status >= 500 -> out5xx.incrementAndGet()
        }
        if (blocked) outBlocked.incrementAndGet()
        if (error) outErrors.incrementAndGet()
        if (micros > 0) {
            outLatencySum.addAndGet(micros)
            outLatencyMax.accumulateAndGet(micros) { a, b -> if (a > b) a else b }
        }
        if (!host.isNullOrBlank()) outHosts.getOrPut(host) { AtomicLong() }.incrementAndGet()
    }

    fun snapshot(): HostStatsSnapshot {
        val total = requests.get()
        val outboundTotal = outTotal.get()
        return HostStatsSnapshot(
            startedAtMs = startedAt,
            uptimeMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L),
            requests = RequestTotals(
                total = total,
                inFlight = inFlight.get(),
                status2xx = status2xx.get(),
                status3xx = status3xx.get(),
                status4xx = status4xx.get(),
                status5xx = status5xx.get(),
            ),
            latency = LatencyStats(
                avgMicros = if (total > 0) latencySum.get() / total else 0L,
                maxMicros = latencyMax.get(),
            ),
            topIps = ips.entries.sortedByDescending { it.value.get() }.take(TOP_N)
                .map { IpCount(it.key, it.value.get()) },
            sseConnections = HostSse.connectionCountNow(),
            outbound = OutboundTotals(
                total = outboundTotal,
                inFlight = outInFlight.get(),
                status2xx = out2xx.get(),
                status3xx = out3xx.get(),
                status4xx = out4xx.get(),
                status5xx = out5xx.get(),
                errors = outErrors.get(),
                blocked = outBlocked.get(),
                avgMicros = if (outboundTotal > 0) outLatencySum.get() / outboundTotal else 0L,
                maxMicros = outLatencyMax.get(),
            ),
            outboundHosts = outHosts.entries.sortedByDescending { it.value.get() }.take(TOP_N)
                .map { HostCount(it.key, it.value.get()) },
        )
    }

    private const val TOP_N = 10
}
