package moe.lolosia.keel.api.worker

import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.cinterop.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import moe.lolosia.keel.abi.c.*
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.debug.Debug
import moe.lolosia.keel.api.error.KeelErrorPayload
import moe.lolosia.keel.api.error.KeelRemoteException
import moe.lolosia.keel.api.host.HostRequestException

/** 反向请求的默认超时；与 `doc/basic-stack-design.md` 一致。 */
private val HOST_TIMEOUT: Duration = 3000.milliseconds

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
 * 请求 Host 并等待同 correlation 的 COMPLETE。
 *
 * - Worker 线程：沿用「等待期间重入事件泵」的实现，启动期 / 生命周期里没有协程也能用；
 * - 其它线程：经 [WorkerBroker] 投递并阻塞等待（同步 API 的兜底），
 *   高频路径请改用异步 / `suspend` 版本。
 */
internal fun callHost(
    subject: ULong,
    payload: ByteArray,
    timeout: Duration = HOST_TIMEOUT,
): ByteArray =
    if (PluginThreads.isWorker()) {
        callHostOnWorker(subject, payload, timeout)
    } else {
        if (!warnedSyncOffWorker) {
            warnedSyncOffWorker = true
            Log.warn(
                "在非 Worker 线程调用了同步 HostLink.request（subject=$subject）；" +
                    "已用阻塞等待兜底，建议改用 ctx.onWorker { } 或异步 API",
                tag = "HostLink",
            )
        }
        runBlocking { callHostAsync(subject, payload, timeout) }
    }

/**
 * 异步请求 Host：任意线程可调用，等待期间只挂起协程，不占用 Worker。
 *
 * 回包由 Worker 泵配对后经 [WorkerBroker] 完成，continuation 在调用方原来的调度器上恢复。
 */
internal suspend fun callHostAsync(
    subject: ULong,
    payload: ByteArray,
    timeout: Duration = HOST_TIMEOUT,
): ByteArray {
    if (PluginWorker.inbox == null || PluginWorker.hostInbox == null) {
        throw HostRequestException(subject.toLong(), "插件尚未启动，无法请求 Host")
    }

    val correlation = WorkerBroker.nextCorrelation()
    val deferred = kotlinx.coroutines.CompletableDeferred<WorkerBroker.Reply>()
    // 先登记再发送：回包不可能早于登记到达
    WorkerBroker.register(correlation, deferred)
    try {
        sendToHost(subject, payload, correlation)
    } catch (t: Throwable) {
        WorkerBroker.discard(correlation)
        throw t
    }

    val effectiveMs = Debug.debugTimeout(timeout).inWholeMilliseconds.coerceAtLeast(1)
    val reply = try {
        withTimeoutOrNull(effectiveMs) { deferred.await() }
    } catch (e: CancellationException) {
        WorkerBroker.discard(correlation)
        throw e
    }
    if (reply == null) {
        WorkerBroker.discard(correlation)
        throw timeout(subject)
    }
    if (reply.status != KEEL_OK.toInt()) throw remoteFailure(subject, reply.payload)
    return reply.payload
}

/**
 * Worker 线程上的同步实现：在插件自己的收件箱上重入事件泵。
 *
 * 回调、服务调用、定时器都不会被饿死；[dispatchEvent] 同时负责完成其它线程的 broker 请求。
 */
private fun callHostOnWorker(
    subject: ULong,
    payload: ByteArray,
    timeout: Duration,
): ByteArray {
    val inbox = PluginWorker.inbox
        ?: throw HostRequestException(subject.toLong(), "插件尚未启动，无法请求 Host")

    val correlation = WorkerBroker.nextCorrelation()
    sendToHost(subject, payload, correlation)

    val deadline = TimeSource.Monotonic.markNow() + Debug.debugTimeout(timeout)
    val event = nativeHeap.alloc<KeelEvent>()
    try {
        while (true) {
            val remaining = deadline - TimeSource.Monotonic.markNow()
            if (remaining <= Duration.ZERO) throw timeout(subject)

            // 分片等待：插件停用后要尽快退出，不能一直等到整个超时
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
                if (replyStatus != KEEL_OK.toInt()) throw remoteFailure(subject, bytes)
                return bytes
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
    }
}

/** 等待期间的重入等待片：决定「插件已停用」被发现的延迟。 */
private val CALL_SLICE: Duration = 100.milliseconds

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
    return event.payload?.reinterpret<ByteVar>()?.readBytes(size) ?: ByteArray(0)
}
