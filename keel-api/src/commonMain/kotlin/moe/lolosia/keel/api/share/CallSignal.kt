package moe.lolosia.keel.api.share

import kotlinx.serialization.Serializable

/**
 * 跨插件调用的链路控制帧：PING / PONG / RST。
 *
 * 只描述 session，不携带业务数据；Host 按 [callId] 反查会话，把帧转给对端。
 * 数据消息本身也算一次存活证明，不额外发 PING。
 *
 * @property callId 本跳调用 id
 * @property rootCallId 整条调用链的根 id
 * @property parentCallId 直接上游调用的 id
 * @property reason RST 的原因；PING / PONG 留空
 * @property progress PONG 可以携带的可选进度文本（例如 `50%`）
 */
@Serializable
data class CallSignal(
    val callId: String,
    val rootCallId: String = "",
    val parentCallId: String = "",
    val reason: String = "",
    val progress: String = "",
) {
    companion object {
        /** 调用方自己的 `withTimeout` / 静默阈值到期。 */
        const val REASON_CALLER_TIMEOUT: String = "caller-timeout"

        /** 调用方插件停用。 */
        const val REASON_CALLER_GONE: String = "caller-gone"

        /** 提供方失联或插件停用。 */
        const val REASON_PROVIDER_GONE: String = "provider-gone"

        /** 提供方执行失败。 */
        const val REASON_PROVIDER_ERROR: String = "provider-error"

        /** Host 找不到调用会话，或会话两端有一端已经不在线。 */
        const val REASON_PEER_GONE: String = "peer-gone"
    }
}
