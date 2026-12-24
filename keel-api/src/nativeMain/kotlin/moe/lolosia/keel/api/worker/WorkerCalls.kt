package moe.lolosia.keel.api.worker

import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.cinterop.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import moe.lolosia.keel.abi.c.*
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.debug.Debug
import moe.lolosia.keel.api.error.CallAbortedException
import moe.lolosia.keel.api.error.KeelErrorPayload
import moe.lolosia.keel.api.error.KeelRemoteException
import moe.lolosia.keel.api.host.HostRequestException
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.CallSignal

/**
 * 控制面请求（配置、资源、句柄查询等）的单次静默上限。
 *
 * 框架不再限制业务调用的总时长：共享对象调用会发心跳，只有连续静默超过阈值才中止。
 * 业务要 SLA 请自己 `withTimeout`。
 */
internal val HOST_TIMEOUT: Duration = 3000.milliseconds

private val json = Json { ignoreUnknownKeys = true }

/** 非 Worker 线程走同步 API 时只告警一次，避免高频路径刷屏。 */
@Volatile
private var warnedSyncOffWorker = false

/**
 * 单向通知：投给 Host 后立即返回。
 *
 * 不等待回包，所以 correlation 为 0；Host 不会为它发 COMPLETE。
 */
internal fun postToHost(subject: ULong, payload: ByteArray) {
    sendToHost(subject, payload)
}

/**
 * 在 Worker 线程上同步执行 [block]；非 Worker 线程调用时切回 Worker 再阻塞等待。
 *
 * 供框架内的同步 API（配置、classpath、日志订阅）保持 Worker 线程亲和，
 * 避免调用方在 compute / IO 协程里触发 `HostLink.request` 的非 Worker 兜底路径。
 */
internal fun <T> onWorkerBlocking(block: () -> T): T =
    if (PluginThreads.isWorker()) block()
    else runBlocking { withContext(WorkerDispatcher) { block() } }

/**
 * 请求 Host 并等待同 correlation 的 COMPLETE。
 *
 * - Worker 线程：沿用「等待期间重入事件泵」的实现，启动期 / 生命周期里没有协程也能用；
 * - 其它线程：经 [WorkerBroker] 投递并阻塞等待（同步 API 的兜底），
 *   高频路径请改用异步 / `suspend` 版本。
 *
 * [timeout] 的语义是**静默阈值**：共享对象调用会周期性发心跳，收到 PONG 就续租；
 * 没有心跳的控制面请求仍然等于原来的单次等待上限。
 */
internal fun callHost(
    subject: ULong,
    payload: ByteArray,
    timeout: Duration = HOST_TIMEOUT,
    call: CallContext? = null,
): ByteArray =
    if (PluginThreads.isWorker()) {
        callHostOnWorker(subject, payload, timeout, call)
    } else {
        if (!warnedSyncOffWorker) {
            warnedSyncOffWorker = true
            Log.warn(
                "在非 Worker 线程调用了同步 HostLink.request（subject=$subject）；" +
                    "已用阻塞等待兜底，建议改用 ctx.onWorker { } 或异步 API",
                tag = "HostLink",
            )
        }
        runBlocking { callHostAsync(subject, payload, timeout, call) }
    }

/**
 * 异步请求 Host：任意线程可调用，等待期间只挂起协程，不占用 Worker。
 *
 * 回包由 Worker 泵配对后经 [WorkerBroker] 完成，continuation 在调用方原来的调度器上恢复。
 * [call] 非空时按 [CallLink] 发心跳并处理 RST，实现「上游问下游是否还活着」。
 */
internal suspend fun callHostAsync(
    subject: ULong,
    payload: ByteArray,
    timeout: Duration = HOST_TIMEOUT,
    call: CallContext? = null,
): ByteArray {
    if (PluginWorker.inbox == null || PluginWorker.hostInbox == null) {
        throw HostRequestException(subject.toLong(), "插件尚未启动，无法请求 Host")
    }

    val correlation = WorkerBroker.nextCorrelation()
    val channel = WorkerBroker.open(correlation)
    // 先登记再发送：回包不可能早于登记到达
    if (call != null) CallRegistry.registerOutgoing(call, correlation)
    try {
        sendToHost(subject, payload, correlation)
    } catch (t: Throwable) {
        WorkerBroker.discard(correlation)
        call?.let { CallRegistry.unregisterOutgoing(it.callId) }
        throw t
    }

    val silence = Debug.debugTimeout(timeout)
    var completed = false
    try {
        return coroutineScope {
            val pinger = call?.let { context ->
                launch {
                    while (isActive) {
                        delay(CallLink.PING_INTERVAL)
                        CallRegistry.sendPing(context)
                    }
                }
            }
            try {
                val reply = awaitReply(channel, silence, subject, call)
                completed = true
                reply
            } finally {
                pinger?.cancel()
            }
        }
    } finally {
        WorkerBroker.discard(correlation)
        if (call != null) {
            CallRegistry.unregisterOutgoing(call.callId)
            // 调用方取消 / 静默超时都要尽力通知下游，避免 owner 侧继续烧资源
            if (!completed) {
                CallRegistry.sendRst(
                    callId = call.callId,
                    rootCallId = call.rootCallId,
                    parentCallId = call.parentCallId,
                    reason = CallSignal.REASON_CALLER_TIMEOUT,
                )
            }
        }
    }
}

/**
 * 等待业务回包；每收到一次心跳就把静默计时重置。
 *
 * @throws CallAbortedException 连续静默超过阈值，或对端发来 RST
 */
private suspend fun awaitReply(
    channel: Channel<WorkerBroker.Signal>,
    silence: Duration,
    subject: ULong,
    call: CallContext?,
): ByteArray {
    var deadline = TimeSource.Monotonic.markNow() + silence
    while (true) {
        val remaining = deadline - TimeSource.Monotonic.markNow()
        if (remaining <= Duration.ZERO) throw silent(subject, silence, call)

        val signal = withTimeoutOrNull(remaining) { channel.receive() }
            ?: throw silent(subject, silence, call)

        when (signal) {
            is WorkerBroker.Signal.Reply -> {
                if (signal.status != KEEL_OK.toInt()) throw remoteFailure(subject, signal.payload)
                return signal.payload
            }

            WorkerBroker.Signal.Alive -> deadline = TimeSource.Monotonic.markNow() + silence

            is WorkerBroker.Signal.Aborted -> throw signal.cause
        }
    }
}

/**
 * Worker 线程上的同步实现：在插件自己的收件箱上重入事件泵。
 *
 * 回调、服务调用、定时器都不会被饿死；[dispatchEvent] 同时负责完成其它线程的 broker 请求。
 * 共享调用会在这里额外收 PING 的应答并续租静默计时。
 */
private fun callHostOnWorker(
    subject: ULong,
    payload: ByteArray,
    timeout: Duration,
    call: CallContext?,
): ByteArray {
    val inbox = PluginWorker.inbox
        ?: throw HostRequestException(subject.toLong(), "插件尚未启动，无法请求 Host")

    val correlation = WorkerBroker.nextCorrelation()
    if (call != null) CallRegistry.registerOutgoing(call, correlation)
    sendToHost(subject, payload, correlation)

    val silence = Debug.debugTimeout(timeout)
    var deadline = TimeSource.Monotonic.markNow() + silence
    var nextPing = TimeSource.Monotonic.markNow() + CallLink.PING_INTERVAL
    var completed = false
    val event = nativeHeap.alloc<KeelEvent>()
    try {
        while (true) {
            val now = TimeSource.Monotonic.markNow()
            if (call != null && now >= nextPing) {
                CallRegistry.sendPing(call)
                nextPing = now + CallLink.PING_INTERVAL
            }

            val remaining = deadline - now
            if (remaining <= Duration.ZERO) {
                throw if (call != null) {
                    CallAbortedException(
                        callId = call.callId,
                        reason = CallSignal.REASON_PROVIDER_GONE,
                        message = "调用方在 $silence 内没有收到对端心跳（callId=${call.callId}）",
                    )
                } else {
                    timeout(subject)
                }
            }

            // 分片等待：插件停用后要尽快退出，不能一直等到整个静默阈值
            val slice = if (remaining < CALL_SLICE) remaining else CALL_SLICE
            val status = keel_queue_pop(
                inbox,
                event.ptr,
                slice.inWholeMilliseconds.coerceAtLeast(1).toUInt(),
            )
            if (status == KEEL_ERR_TIMEOUT) {
                if (PluginWorker.plugin == null) throw disabled(subject)
                continue
            }
            if (status != KEEL_OK) throw timeout(subject)

            if (event.kind.toInt() == KEEL_EVENT_COMPLETE.toInt() &&
                event.correlation == correlation
            ) {
                val bytes = readPayload(event)
                val replyStatus = event.status
                event.release?.invoke(event.release_user, event.ptr)
                completed = true
                if (replyStatus != KEEL_OK.toInt()) throw remoteFailure(subject, bytes)
                return bytes
            }

            // 链路控制帧要在通用分发之前处理：PONG 续租、RST 立即中止
            if (call != null && event.kind.toInt() == KEEL_EVENT_COMMAND.toInt()) {
                val control = readControlSubject(event, call)
                if (control != null) {
                    if (control == HostSubjects.CALL_PONG.toULong()) {
                        deadline = TimeSource.Monotonic.markNow() + silence
                    } else {
                        throw CallAbortedException(
                            callId = call.callId,
                            reason = CallSignal.REASON_PROVIDER_GONE,
                            message = "调用已被对端中止（callId=${call.callId}）",
                        )
                    }
                    continue
                }
            }

            try {
                dispatchEvent(event)
            } catch (e: Throwable) {
                Log.error("等待 Host 回包期间的事件处理失败", cause = e)
            } finally {
                event.release?.invoke(event.release_user, event.ptr)
            }
            if (PluginWorker.plugin == null) {
                throw disabled(subject)
            }
        }
    } finally {
        nativeHeap.free(event)
        if (call != null) {
            CallRegistry.unregisterOutgoing(call.callId)
            if (!completed) {
                CallRegistry.sendRst(
                    callId = call.callId,
                    rootCallId = call.rootCallId,
                    parentCallId = call.parentCallId,
                    reason = CallSignal.REASON_CALLER_TIMEOUT,
                )
            }
        }
    }
}

/**
 * 识别属于 [call] 的控制帧。
 *
 * 命中时已经释放载荷，调用方不能再 dispatch 这条事件；返回对应的 subject。
 */
private fun readControlSubject(event: KeelEvent, call: CallContext): ULong? {
    val subject = event.subject
    if (subject != HostSubjects.CALL_PONG.toULong() && subject != HostSubjects.CALL_RST.toULong()) {
        return null
    }
    val signal = try {
        ServiceWire.decode(CallSignal.serializer(), readPayload(event))
    } catch (_: Throwable) {
        null
    }
    // 不是本调用的控制帧：保留所有权，交给通用分发（由它 release）
    if (signal == null || signal.callId != call.callId) return null
    event.release?.invoke(event.release_user, event.ptr)
    return subject
}

/** 等待期间的重入等待片：决定「插件已停用」被发现的延迟。 */
private val CALL_SLICE: Duration = 100.milliseconds

private fun silent(subject: ULong, silence: Duration, call: CallContext?): Throwable =
    if (call != null) {
        CallAbortedException(
            callId = call.callId,
            reason = CallSignal.REASON_PROVIDER_GONE,
            message = "调用方在 $silence 内没有收到对端心跳（callId=${call.callId}）",
        )
    } else {
        timeout(subject)
    }

private fun disabled(subject: ULong): HostRequestException =
    HostRequestException(subject.toLong(), "插件已停用，Host 请求被取消")

private fun timeout(subject: ULong): HostRequestException =
    HostRequestException(subject.toLong(), "Host 请求超时：subject=$subject")

private fun remoteFailure(subject: ULong, bytes: ByteArray): Throwable {
    val payload = runCatching {
        json.decodeFromString<KeelErrorPayload>(bytes.decodeToString())
    }.getOrNull()
    return if (payload != null) {
        KeelRemoteException(payload.plugin, payload.chain)
    } else {
        HostRequestException(subject.toLong(), "Host 请求失败：subject=$subject")
    }
}

private fun readPayload(event: KeelEvent): ByteArray {
    val size = event.payload_size.toInt()
    if (size <= 0) return ByteArray(0)
    val source = event.payload ?: return ByteArray(0)
    // 与 payloadOf 同理：用 C 的 memcpy，不用逐字节的 readBytes
    return ByteArray(size).also { bytes ->
        bytes.usePinned { keel_payload_copy(it.addressOf(0), source, size.toUInt()) }
    }
}
