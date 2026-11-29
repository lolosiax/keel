package moe.lolosia.keel.api.error

/**
 * 跨插件调用被链路控制面中止。
 *
 * 典型原因：对端连续多个心跳周期没有响应、对端插件停用、Host 找不到会话。
 * 它表示“链路已经不可用”，而不是业务流程里的失败；调用方可以重试或降级。
 *
 * @property callId 被中止的调用 id
 * @property reason 中止原因，取值见 `CallSignal.REASON_*`
 */
class CallAbortedException(
    val callId: String,
    val reason: String,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
