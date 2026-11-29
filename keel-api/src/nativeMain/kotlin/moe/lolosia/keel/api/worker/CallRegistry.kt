package moe.lolosia.keel.api.worker

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.cinterop.CPointer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import moe.lolosia.keel.abi.c.KeelLock
import moe.lolosia.keel.abi.c.keel_lock_create
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.error.CallAbortedException
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.CallSignal

/**
 * 当前正在服务的跨插件调用。
 *
 * 分发器在执行远端调用期间把它放进协程上下文：嵌套调用据此继承 `rootCallId`，
 * 并把本跳的 `callId` 填成子会话的 `parentCallId`，Host 才能沿调用树传播 RST。
 */
internal data class CallContext(
    val callId: String,
    val rootCallId: String,
    val parentCallId: String = "",
) : AbstractCoroutineContextElement(CallContext) {

    companion object Key : CoroutineContext.Key<CallContext>
}

/** 心跳与租约的默认参数。 */
internal object CallLink {

    /** 调用方发送 PING 的周期。 */
    val PING_INTERVAL: Duration = 2.seconds

    /** 连续 [MAX_MISSED] 个周期没有回应就认为对端失联。 */
    const val MAX_MISSED: Int = 3

    /** 静默阈值；业务要 SLA 自己 `withTimeout`，框架只判断「活着」。 */
    val MAX_SILENCE: Duration = PING_INTERVAL * MAX_MISSED

    /** Host 为无法心跳的旧会话保留的最长时间。 */
    const val ORPHAN_TTL_MS: Long = 5 * 60 * 1000L
}

/**
 * 插件侧在途调用会话表。
 *
 * - **出站**（本插件是调用方）：`callId → correlation`，收到 PONG / RST 时唤醒等待方；
 * - **入站**（本插件是提供方）：`callId → Job`，收到 PING 时续租，收到 RST 或长时间
 *   没有 PING 时取消本地协程，避免孤儿 AI 任务继续消耗资源。
 *
 * 表可能从 Worker 泵与 compute 线程同时访问，统一用 C 互斥量保护；锁内不做挂起操作。
 */
internal object CallRegistry {

    private class Outgoing(val correlation: ULong, val rootCallId: String)

    private class Incoming(
        val callerModule: Long,
        val rootCallId: String,
        val parentCallId: String,
        val job: Job,
        var lastSeenMs: Long,
    )

    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建调用会话锁失败")

    private val clock = TimeSource.Monotonic.markNow()

    private val outgoing = mutableMapOf<String, Outgoing>()
    private val incoming = mutableMapOf<String, Incoming>()

    /** 全插件共用一个看门狗，避免每次调用都留一条定时协程。 */
    private var watchdog: Job? = null

    /** 调用 id 带插件前缀，避免不同插件各自计数时撞车。 */
    fun nextCallId(): String = "${PluginWorker.pluginId}:${WorkerBroker.nextCorrelation()}"

    fun registerOutgoing(call: CallContext, correlation: ULong) {
        lock.withNativeLock {
            outgoing[call.callId] = Outgoing(correlation, call.rootCallId)
        }
    }

    fun unregisterOutgoing(callId: String) {
        lock.withNativeLock { outgoing.remove(callId) }
    }

    /** 提供方的 PONG 到达；返回 false 表示调用方已经不再等待。 */
    fun onPong(callId: String): Boolean {
        val record = lock.withNativeLock { outgoing[callId] } ?: return false
        return WorkerBroker.heartbeat(record.correlation)
    }

    /** 提供方发来的 RST：让等待方抛出 [CallAbortedException]。 */
    fun abortOutgoing(callId: String, reason: String): Boolean {
        val record = lock.withNativeLock { outgoing[callId] } ?: return false
        val failure = CallAbortedException(
            callId = callId,
            reason = reason,
            message = "跨插件调用被中止：$reason（callId=$callId）",
        )
        return WorkerBroker.abort(record.correlation, failure)
    }

    fun registerIncoming(call: CallContext, callerModule: Long, job: Job) {
        lock.withNativeLock {
            incoming[call.callId] = Incoming(
                callerModule = callerModule,
                rootCallId = call.rootCallId,
                parentCallId = call.parentCallId,
                job = job,
                lastSeenMs = nowMs(),
            )
        }
    }

    fun touchIncoming(callId: String) {
        lock.withNativeLock {
            incoming[callId]?.lastSeenMs = nowMs()
        }
    }

    fun removeIncoming(callId: String) {
        lock.withNativeLock { incoming.remove(callId) }
    }

    /**
     * 入站调用长时间没有 PING：取消本地协程并通知上游。
     *
     * 由 [startWatchdog] 周期调用；会话已经结束时返回 false。
     */
    fun expireIncoming(callId: String): Boolean {
        val record = lock.withNativeLock { incoming[callId] } ?: return false
        if (nowMs() - record.lastSeenMs <= CallLink.MAX_SILENCE.inWholeMilliseconds) return false
        lock.withNativeLock { incoming.remove(callId) }
        Log.warn(
            "调用 $callId 超过 ${CallLink.MAX_SILENCE} 没有心跳，取消本地任务",
            tag = "Shared",
        )
        sendRst(
            callId = callId,
            rootCallId = record.rootCallId,
            parentCallId = record.parentCallId,
            reason = CallSignal.REASON_CALLER_GONE,
        )
        record.job.cancel(
            CancellationException("调用 $callId 的上游已失联", CallAbortedException(
                callId = callId,
                reason = CallSignal.REASON_CALLER_GONE,
                message = "上游插件 ${record.callerModule} 已失联",
            )),
        )
        return true
    }

    /** 收到 RST：同时处理出站等待与入站任务，重复到达是幂等的。 */
    fun onRst(signal: CallSignal) {
        abortOutgoing(signal.callId, signal.reason.ifEmpty { "rst" })
        val record = lock.withNativeLock { incoming.remove(signal.callId) } ?: return
        val failure = CallAbortedException(
            callId = signal.callId,
            reason = signal.reason.ifEmpty { "rst" },
            message = "调用已被上游取消：${signal.reason.ifEmpty { "rst" }}",
        )
        record.job.cancel(CancellationException(failure.message, failure))
    }

    /** 插件停用：清空会话；等待方由 [WorkerBroker.cancelAll] 统一唤醒。 */
    fun reset() {
        watchdog?.cancel()
        watchdog = null
        val jobs = lock.withNativeLock {
            val snapshot = incoming.values.map(Incoming::job)
            incoming.clear()
            outgoing.clear()
            snapshot
        }
        jobs.forEach { job ->
            job.cancel(CancellationException("插件已停用，调用被取消"))
        }
    }

    /** 插件启动后调用；周期检查入站会话是否长时间没有心跳。 */
    fun startWatchdog() {
        if (watchdog != null) return
        watchdog = WorkerScope.launch {
            while (isActive) {
                delay(CallLink.PING_INTERVAL.inWholeMilliseconds)
                val ids = lock.withNativeLock { incoming.keys.toList() }
                ids.forEach { expireIncoming(it) }
            }
        }
    }

    fun sendPing(call: CallContext) {
        postControl(
            HostSubjects.CALL_PING,
            CallSignal(call.callId, call.rootCallId, call.parentCallId),
        )
    }

    fun sendPong(signal: CallSignal) {
        postControl(HostSubjects.CALL_PONG, signal)
    }

    fun sendRst(callId: String, rootCallId: String, parentCallId: String = "", reason: String) {
        postControl(
            HostSubjects.CALL_RST,
            CallSignal(
                callId = callId,
                rootCallId = rootCallId,
                parentCallId = parentCallId,
                reason = reason,
            ),
        )
    }

    private fun postControl(subject: Long, signal: CallSignal) {
        sendToHost(
            subject.toULong(),
            ServiceWire.encode(CallSignal.serializer(), signal),
        )
    }

    private fun nowMs(): Long = clock.elapsedNow().inWholeMilliseconds
}
