package moe.lolosia.keel.ui

import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer

/**
 * UI RPC 客户端（页面侧与插件自检共用）。
 *
 * 一次 `callRaw` 就是一次模拟的 suspend 调用：分配 callId → 编码请求 → 等传输返回 →
 * 校验应答 → 解出业务结果或抛出 [UiRemoteException]。continuation 永远不会跨运行时，
 * 每一层只在自己的运行时里 resume 本地协程。
 */
class KeelUiClient(
    private val transport: UiTransport,
    /** 本页面所属或请求目标的默认插件 id；请求默认带上它，供路由与审计使用。 */
    val pluginId: String,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {

    private var sequence: Long = 0

    /** 发起一次原始调用，返回业务返回值字节；Unit 方法返回空数组。 */
    suspend fun callRaw(
        apiId: String,
        method: String,
        args: ByteArray = ByteArray(0),
        timeoutMs: Long = this.timeoutMs,
        pluginId: String = this.pluginId,
    ): ByteArray {
        val callId = nextCallId(pluginId)
        val request = UiCallRequest(
            callId = callId,
            pluginId = pluginId,
            apiId = apiId,
            method = method,
            args = args,
        )
        val replyBytes = withTimeout(timeoutMs) {
            transport.request(UiWire.encodeRequest(request))
        }
        val reply = try {
            UiWire.decodeReply(replyBytes)
        } catch (e: Throwable) {
            throw UiProtocolException("UI RPC 应答解码失败（$apiId.$method）", e)
        }
        if (reply.callId != callId) {
            throw UiProtocolException(
                "UI RPC 应答 id 不匹配：期望 $callId，实际 ${reply.callId}",
            )
        }
        val error = reply.error
        if (!reply.ok || error != null) {
            throw UiRemoteException(
                code = error?.code ?: -1,
                message = error?.message?.takeIf { it.isNotBlank() }
                    ?: "UI RPC 调用失败（$apiId.$method）",
            )
        }
        return reply.result
    }

    /** 发起一次有返回值的调用并按 [resultSerializer] 解码。 */
    suspend fun <R> call(
        apiId: String,
        method: String,
        args: ByteArray = ByteArray(0),
        resultSerializer: KSerializer<R>,
        timeoutMs: Long = this.timeoutMs,
    ): R {
        val bytes = callRaw(apiId, method, args, timeoutMs)
        return try {
            UiWire.decode(resultSerializer, bytes)
        } catch (e: Throwable) {
            throw UiProtocolException("UI RPC 返回值解码失败（$apiId.$method）", e)
        }
    }

    /** 发起一次无返回值（Unit）的调用。 */
    suspend fun callUnit(
        apiId: String,
        method: String,
        args: ByteArray = ByteArray(0),
        timeoutMs: Long = this.timeoutMs,
    ) {
        callRaw(apiId, method, args, timeoutMs)
    }

    private fun nextCallId(pluginId: String): String {
        sequence += 1
        return "$pluginId:$sequence"
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L
    }
}
