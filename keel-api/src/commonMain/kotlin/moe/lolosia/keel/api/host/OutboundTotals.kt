package moe.lolosia.keel.api.host

import kotlinx.serialization.Serializable

/**
 * 出站 HTTP / WebSocket 的累计统计。
 *
 * [blocked] 是被出站中间件拒绝的次数（没有真正发出网络请求）；
 * [errors] 是传输层失败（连接失败、超时等），不包含 4xx / 5xx 业务状态码。
 */
@Serializable
data class OutboundTotals(
    val total: Long = 0L,
    val inFlight: Int = 0,
    val status2xx: Long = 0L,
    val status3xx: Long = 0L,
    val status4xx: Long = 0L,
    val status5xx: Long = 0L,
    val errors: Long = 0L,
    val blocked: Long = 0L,
    val avgMicros: Long = 0L,
    val maxMicros: Long = 0L,
)
