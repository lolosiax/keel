package moe.lolosia.keel.host.plugin

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.pointed
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import moe.lolosia.keel.abi.c.*
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.PluginMetadata
import moe.lolosia.keel.api.debug.Debug
import moe.lolosia.keel.api.config.*
import moe.lolosia.keel.api.error.KeelErrorEntry
import moe.lolosia.keel.api.error.KeelErrorPayload
import moe.lolosia.keel.api.host.*
import moe.lolosia.keel.api.http.*
import moe.lolosia.keel.api.log.*
import moe.lolosia.keel.api.messaging.*
import moe.lolosia.keel.api.res.ResourceRegistration
import moe.lolosia.keel.api.scripts.*
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.*
import moe.lolosia.keel.api.storage.*
import moe.lolosia.keel.api.ui.UiPageUnregisterRequest
import moe.lolosia.keel.api.ui.UiPagesReply
import moe.lolosia.keel.api.web.RouteRegistration
import moe.lolosia.keel.host.HostLogSource
import moe.lolosia.keel.host.HostMetrics
import moe.lolosia.keel.host.LogArchive
import moe.lolosia.keel.host.LogHub
import moe.lolosia.keel.host.auth.HostAuth
import moe.lolosia.keel.host.config.HostConfigs
import moe.lolosia.keel.host.console.HostConsole
import moe.lolosia.keel.host.outbound.HostOutbound
import moe.lolosia.keel.host.res.HostSites
import moe.lolosia.keel.host.route.HostPermissionCatalog
import moe.lolosia.keel.host.route.HostRoutes
import moe.lolosia.keel.host.script.ScriptHost
import moe.lolosia.keel.host.shared.HostCalls
import moe.lolosia.keel.host.shared.HostShared
import moe.lolosia.keel.host.shared.HostSharedStreams
import moe.lolosia.keel.host.sse.HostSse
import moe.lolosia.keel.host.storage.HostStorage
import moe.lolosia.keel.host.ui.HostUiRegistry
import moe.lolosia.keel.host.ws.HostWebSockets
import moe.lolosia.keel.ui.UiCallReply
import moe.lolosia.keel.ui.UiError
import moe.lolosia.keel.ui.UiPage
import moe.lolosia.keel.ui.UiWire

/** 插件间调用的 Host 侧兜底超时；调用方自己的 3s 超时通常先到。 */
private const val SERVICE_TIMEOUT_MS = 5000L

/**
 * 带心跳的共享调用在 Host 侧保留的最长时间。
 *
 * 真正的存活判断由两端心跳负责；这里只清理「两端都没了但没人发 RST」的残留，
 * 每次收到 PING / PONG 都会续租。
 */
private const val ORPHAN_TTL_MS = 5 * 60 * 1000L

/** 业务 subject 从 0x1000 开始；协议 subject 仍由各自的处理器消费。 */
private const val BUSINESS_SUBJECT_MIN = 0x1000uL

/** 外部线程提交请求的上限；满了就让提交方挂起（背压），不再无界堆积。 */
private const val INCOMING_CAPACITY = 256

/** 回包 / 控制面事件的投递等待：不能丢，等 Unblocked 的插件泵取走。 */
private const val REPLY_PUSH_TIMEOUT_MS = 2000u

/** 普通数据面转发的等待：短暂等待取走，超时告警而不是静默丢弃。 */
private const val FORWARD_PUSH_TIMEOUT_MS = 200u

/** 每插件在途 HTTP 许可；超过后在 Host 入口直接 503。 */
internal const val MAX_INFLIGHT_HTTP = 64

/**
 * 调试会话期间把等待上限放宽成 [Debug.debugTimeout]。
 *
 * 断点停住的是对端的执行线程，它本来就不可能回包；按原超时判成「无响应」
 * 会让上游任务白白失败，而这类失败在调试时是纯噪音。调用方显式写的
 * `withTimeout` 不受影响：那属于它自己的语义。
 */
private fun debugTimeoutMs(baseMs: Long): Long =
    Debug.debugTimeout(baseMs.milliseconds).inWholeMilliseconds

/** 一次 Host → 插件的在途请求；[reply] 由泵线程完成。 */
internal class HostRequest(
    val pluginId: ULong,
    val subject: ULong,
    val payload: ByteArray?,
    val timeoutMs: Long,
) {
    val reply = CompletableDeferred<HostEvent?>()
    var correlation: ULong = 0uL
    var deadlineMs: Long = 0L
}

/** 一条插件 → 插件的在途请求；Host 只负责按 id 转发与带回包。 */
private class Forward(
    val callerId: ULong,
    val callerCorrelation: ULong,
    val providerId: ULong,
    var deadlineMs: Long,
    /** 转发给提供方时使用的 subject，回包与超时错误都原样带回。 */
    val subject: ULong,
    /** 远程构造：提供者回执后补全句柄表，并把 `SharedHandleReply` 回给创建者。 */
    val createHandle: Long? = null,
    /** `initialization` 调用：成功后转 Open，失败 / 超时转 Closed。 */
    val initializationHandle: Long? = null,
    /** 带心跳的共享调用 id；完成 / 超时时同步清理会话表。 */
    val callId: String? = null,
)

/** `initialization` / `initialization/...` 线名；只有创建者能在 Creating 状态调用。 */
private fun SharedCall.isInitialization(): Boolean =
    method == "initialization" || method.startsWith("initialization/")

/**
 * Host 侧事件泵。
 *
 * 长驻 Host 应持续消费收件箱；CLI 在退出前用 [drain] 清空积压的插件日志。
 * 日志就地消费；`target` 非 0 的事件按 plugin_id 转发给目标插件 inbox。
 *
 * 请求 / 应答：外部线程（Ktor）经 [request] 把请求交给这里的队列并挂起，
 * 泵线程持有 pending 表，收到同 correlation 的 COMPLETE 后 resume。
 * pending 表因此只被泵线程访问，不需要锁。
 */
internal object HostPump {

    /** 同一种「无法处理」只告警一次，避免事件风暴时刷屏。 */
    private val warned = mutableSetOf<String>()

    private val clock = TimeSource.Monotonic.markNow()

    /**
     * 外部线程投进来的请求；只由泵线程取出。
     *
     * 固定容量：满时 [request] 的 `send` 会挂起调用方（Ktor 协程），
     * 压力自然回到 HTTP 边缘，而不是在 Host 里无界堆积。
     */
    private val incoming = Channel<HostRequest>(INCOMING_CAPACITY)

    /** correlation → 在途请求；只在泵线程读写。 */
    private val pending = mutableMapOf<ULong, HostRequest>()

    /** Host 分配的 correlation → 插件间在途调用；只在泵线程读写。 */
    private val forwards = mutableMapOf<ULong, Forward>()

    /** 每插件在途 HTTP 许可；跨线程访问，必须经 [admissionLock]。 */
    private val admissionLock = keel_lock_create() ?: error("创建在途许可锁失败")
    private val inflight = mutableMapOf<ULong, Int>()

    /** 原子地占用一个在途名额；超过 [MAX_INFLIGHT_HTTP] 返回 false。 */
    fun tryAdmit(pluginId: ULong): Boolean = withAdmissionLock {
        val current = inflight[pluginId] ?: 0
        if (current >= MAX_INFLIGHT_HTTP) return@withAdmissionLock false
        inflight[pluginId] = current + 1
        true
    }

    /** 归还一个在途名额。 */
    fun releaseAdmission(pluginId: ULong) {
        withAdmissionLock {
            val current = inflight[pluginId] ?: return@withAdmissionLock
            if (current <= 1) inflight.remove(pluginId) else inflight[pluginId] = current - 1
        }
    }

    /** 当前在途数量（只读快照，用于告警 / 诊断）。 */
    fun inflightOf(pluginId: ULong): Int = withAdmissionLock { inflight[pluginId] ?: 0 }

    private inline fun <T> withAdmissionLock(block: () -> T): T {
        keel_lock_acquire(admissionLock)
        try {
            return block()
        } finally {
            keel_lock_release(admissionLock)
        }
    }

    /** 非阻塞地取空当前收件箱。 */
    fun drain() {
        dispatchIncoming()
        expireRequests()
        while (popHostEventRaw(0u) { event -> dispatch(event) }) {
            // 返回 false 表示收件箱已空
        }
        expireRequests()
        LogHub.flushWakes()
    }

    /** 阻塞等待并处理一条事件；长驻 Host 的主循环每轮调用一次。 */
    fun serve(timeoutMs: UInt = 200u) {
        dispatchIncoming()
        expireRequests()
        popHostEventRaw(timeoutMs) { event -> dispatch(event) }
        expireRequests()
        LogHub.flushWakes()
    }

    /**
     * 从任意线程发起一次请求。
     *
     * 挂起当前协程，泵线程收到同 correlation 的 COMPLETE 后完成 [HostRequest.reply]。
     * `ApplicationCall` / `Continuation` 不跨 ABI，跨界只有 correlation 与载荷。
     *
     * @return 超时或插件不在线时返回 null
     */
    suspend fun request(
        pluginId: ULong,
        subject: ULong,
        payload: ByteArray? = null,
        timeoutMs: Long = 2000,
        trace: IntArray? = null,
    ): HostEvent? {
        // 调试期间对端可能停在断点上：放宽超时，否则会被误判成「插件无响应」
        val effectiveMs = debugTimeoutMs(timeoutMs)
        val request = HostRequest(pluginId, subject, payload, effectiveMs)
        // correlation 在这里先定下来：它要随 WAITING 快照一起给 IDE，用于跨 image 拼栈
        request.correlation = nextCorrelation()
        Debug.requestStart(request.correlation.toLong(), Log.site(), trace)
        // incoming 有界：满了就挂起提交方（Ktor 协程），而不是无限堆积。
        // 提交与等待共用一个超时，避免两段各等一次把上游拖到两倍时长。
        return withTimeoutOrNull(effectiveMs) {
            incoming.send(request)
            // 泵线程可能正阻塞在 200ms 的 pop 里；投一条 WAKE 让它立刻处理新请求
            wakeHostPump()
            request.reply.await()
        }
    }

    /**
     * 处理一条原始事件。
     *
     * @return true 表示载荷所有权已转移给目标插件（由它 release）；false 由调用方归还
     */
    fun dispatch(event: CPointer<KeelEvent>): Boolean {
        val e = event.pointed
        val kind = e.kind.toInt()

        // Host 内部唤醒：立刻把外部线程提交的请求转给插件，不再等 pop 超时
        if (kind == KEEL_EVENT_COMMAND.toInt() &&
            e.target == 0uL &&
            e.subject == KEEL_SUBJECT_WAKE.toULong()
        ) {
            dispatchIncoming()
            return false
        }

        if (kind == KEEL_EVENT_COMPLETE.toInt()) {
            val request = pending.remove(e.correlation)
            if (request != null) {
                request.reply.complete(snapshotOf(event))
                return false
            }
            val forward = forwards.remove(e.correlation)
            if (forward != null) {
                completeForward(forward, snapshotOf(event))
                return false
            }
        }

        if (kind == KEEL_EVENT_LOG.toInt()) {
            handleLogEvent(snapshotOf(event))
            return false
        }

        if (kind == KEEL_EVENT_COMMAND.toInt() && e.target == 0uL) {
            if (e.subject == KEEL_SUBJECT_ROUTE_REGISTER.toULong()) {
                handleSnapshot(snapshotOf(event))
                return false
            }

            // 其余业务 subject 是插件 → Host 的请求；协议 subject 落到下面的告警
            if (e.subject >= BUSINESS_SUBJECT_MIN) {
                handleHostRequest(snapshotOf(event))
                return false
            }
        }

        val target = e.target
        if (target == 0uL) {
            warnOnce("kind=$kind", "Host 没有该事件的处理器")
            return false
        }

        val inbox = pluginInbox(target)
        if (inbox == null) {
            warnOnce("kind=$kind->$target", "目标插件不在线")
            return false
        }
        val status = keel_queue_push(inbox, event, FORWARD_PUSH_TIMEOUT_MS)
        if (status == KEEL_OK) return true
        warnOnce(
            "push-full->$target",
            "目标插件收件箱拒绝事件（status=$status，${pluginInboxStats(target)}）；" +
                "Host 不会静默丢弃，调用方会收到超时 / 失败",
        )
        return false
    }

    private fun warnOnce(key: String, reason: String) {
        if (!warned.add(key)) return
        Log.warn("丢弃事件 $key：$reason", tag = "EventBus")
    }

    /**
     * 处理不依赖原始指针的事件（启动等待期、阻塞请求期间使用）。
     *
     * 目前只认路由注册与资源挂载注册；返回 true 表示事件已被消费。
     */
    fun handleSnapshot(event: HostEvent): Boolean {
        val routeRegister = event.subject == KEEL_SUBJECT_ROUTE_REGISTER.toULong()
        val resourceRegister = event.subject == HostSubjects.RESOURCE_REGISTER.toULong()
        val uiRegister = event.subject == HostSubjects.UI_PAGE_REGISTER.toULong()
        val uiUnregister = event.subject == HostSubjects.UI_PAGE_UNREGISTER.toULong()
        if (event.kind != KEEL_EVENT_COMMAND.toInt() ||
            event.target != 0uL ||
            (!routeRegister && !resourceRegister && !uiRegister && !uiUnregister)
        ) {
            return false
        }

        val payload = event.payload ?: return true
        if (uiRegister || uiUnregister) {
            handleUiPageNotification(
                event.source,
                if (uiRegister) HostSubjects.UI_PAGE_REGISTER else HostSubjects.UI_PAGE_UNREGISTER,
                payload,
            )
            return true
        }
        if (event.subject == HostSubjects.RESOURCE_REGISTER.toULong()) {
            try {
                HostSites.registerProgrammatic(
                    event.source,
                    ServiceWire.decode(ResourceRegistration.serializer(), payload),
                )
            } catch (err: Throwable) {
                Log.warn("资源挂载注册失败：${err.message}", tag = "Res")
            }
            return true
        }
        try {
            val registration = Json.decodeFromString<RouteRegistration>(payload.decodeToString())
            HostRoutes.register(event.source, registration.routes)
            HostPermissionCatalog.register(event.source, registration.permissions)
        } catch (err: Throwable) {
            Log.warn("路由注册失败：${err.message}", tag = "Router")
        }
        return true
    }

    /**
     * 插件 → 插件的请求：解析 [Message]、按 manifest id 找到目标、换 correlation 转发。
     *
     * 提供方回 COMPLETE 后由 [completeForward]
     * 把 correlation 换回调用方当初的值。
     */
    private fun routeMessageRequest(event: HostEvent) {
        val message = try {
            MessageWire.decode(event.payload ?: ByteArray(0))
        } catch (error: Throwable) {
            replyServiceError(
                event.source,
                event.correlation,
                "message payload cannot be decoded: ${error.message}",
                HostSubjects.MESSAGE_REQUEST.toULong(),
            )
            return
        }

        val target = HostPlugins.find(message.target)?.takeIf { it.enabled }
        if (target == null) {
            replyServiceError(
                event.source,
                event.correlation,
                "message target unavailable: ${message.target}",
                HostSubjects.MESSAGE_REQUEST.toULong(),
            )
            return
        }

        val wire = MessageWire.encode(
            message.copy(source = HostPluginIds.nameOf(event.source).orEmpty()),
        )
        val correlation = nextCorrelation()
        if (!pushToPlugin(
                pluginId = target.pluginId,
                kind = KEEL_EVENT_COMMAND.toInt(),
                subject = KEEL_SUBJECT_MESSAGE.toULong(),
                correlation = correlation,
                payload = wire,
                source = event.source,
            )
        ) {
            replyServiceError(
                event.source,
                event.correlation,
                "message target offline: ${message.target}",
                HostSubjects.MESSAGE_REQUEST.toULong(),
            )
            return
        }

        forwards[correlation] = Forward(
            callerId = event.source,
            callerCorrelation = event.correlation,
            providerId = target.pluginId,
            deadlineMs = nowMs() + debugTimeoutMs(SERVICE_TIMEOUT_MS),
            subject = KEEL_SUBJECT_MESSAGE.toULong(),
        )
    }

    /** 插件 → 插件的单向通知：目标不在线只告警，不影响调用方。 */
    private fun routeMessagePost(source: ULong, payload: ByteArray?): ByteArray {
        val message = decodeFramePayload(payload, "插件消息") { MessageWire.decode(it) }
        val target = HostPlugins.find(message.target)?.takeIf { it.enabled }
        if (target == null) {
            warnOnce("message-post:${message.target}", "消息目标不可用：${message.target}")
            return ByteArray(0)
        }

        val wire = MessageWire.encode(
            message.copy(source = HostPluginIds.nameOf(source).orEmpty()),
        )
        if (!pushToPlugin(
                pluginId = target.pluginId,
                kind = KEEL_EVENT_COMMAND.toInt(),
                subject = KEEL_SUBJECT_MESSAGE.toULong(),
                correlation = 0uL,
                payload = wire,
                source = source,
            )
        ) {
            warnOnce("message-post-offline:${message.target}", "消息目标离线：${message.target}")
        }
        return ByteArray(0)
    }

    /**
     * 脚本 outbox → 插件消息。
     *
     * 与插件自己的 `Messenger.post` 走同一条路由：目标缺失 / 队列满时丢弃并告警。
     */
    internal fun postScriptMessage(source: ULong, target: String, channel: String, payload: ByteArray) {
        routeMessagePost(
            source,
            MessageWire.encode(
                Message(target = target, channel = channel, payload = payload),
            ),
        )
    }

    /**
     * 共享对象调用：按句柄找到所有者 / 声明方，换一个 Host correlation 转发。
     *
     * 带基类体的类型先发声明方（影子），影子命中 override 时再带 `owner = true` 发回来；
     * Host 把实例方上报的 override 集合填进载荷，接收方不需要额外查询。
     */
    private fun routeSharedCall(event: HostEvent) {
        val call = try {
            ServiceWire.decode(SharedCall.serializer(), event.payload ?: ByteArray(0))
        } catch (error: Throwable) {
            replyServiceError(
                event.source,
                event.correlation,
                "shared call payload cannot be decoded: ${error.message}",
                HostSubjects.SHARED_CALL.toULong(),
            )
            return
        }

        val entry = HostShared.entry(call.handle)
        if (entry == null) {
            replyServiceError(
                event.source,
                event.correlation,
                "shared object closed: ${call.handle}",
                HostSubjects.SHARED_CALL.toULong(),
            )
            return
        }
        if (call.typeId !in entry.types) {
            replyServiceError(
                event.source,
                event.correlation,
                "type ${call.typeId} is not exported by handle ${call.handle}",
                HostSubjects.SHARED_CALL.toULong(),
            )
            return
        }

        // Creating 时只放行创建者的 initialization；其余方法等初始化成功后再来
        val initializing = call.isInitialization()
        if (entry.state != HostShared.State.Open && !initializing) {
            replyServiceError(
                event.source,
                event.correlation,
                "shared object not initialized: ${call.handle}",
                HostSubjects.SHARED_CALL.toULong(),
            )
            return
        }
        if (initializing && event.source != entry.creator) {
            replyServiceError(
                event.source,
                event.correlation,
                "only the creator can initialize handle ${call.handle}",
                HostSubjects.SHARED_CALL.toULong(),
            )
            return
        }

        val target = HostShared.targetOf(entry, call)
        val payload = ServiceWire.encode(
            SharedCall.serializer(),
            call.copy(overrides = entry.overrides.sorted()),
        )
        val correlation = nextCorrelation()
        if (!pushToPlugin(
                pluginId = target,
                kind = KEEL_EVENT_COMMAND.toInt(),
                subject = HostSubjects.SHARED_CALL.toULong(),
                correlation = correlation,
                payload = payload,
                source = event.source,
            )
        ) {
            replyServiceError(
                event.source,
                event.correlation,
                "shared object owner offline: handle=${call.handle}",
                HostSubjects.SHARED_CALL.toULong(),
            )
            return
        }
        forwards[correlation] = Forward(
            callerId = event.source,
            callerCorrelation = event.correlation,
            providerId = target,
            deadlineMs = nowMs() + forwardBudget(call.callId),
            subject = HostSubjects.SHARED_CALL.toULong(),
            initializationHandle = if (initializing) call.handle else null,
            callId = call.callId.takeIf { it.isNotEmpty() },
        )
        if (call.callId.isNotEmpty()) {
            HostCalls.open(call, event.source, target, correlation, nowMs())
        }
    }

    /**
     * 远程构造：占一个句柄，转发给提供者实例化。
     *
     * 提供者回执后由 [completeForward] 补全句柄表，并把 `SharedHandleReply` 回给创建者。
     */
    private fun routeSharedCreate(event: HostEvent) {
        val request = try {
            ServiceWire.decode(SharedCreateRequest.serializer(), event.payload ?: ByteArray(0))
        } catch (error: Throwable) {
            replyServiceError(
                event.source,
                event.correlation,
                "shared create payload cannot be decoded: ${error.message}",
                HostSubjects.PUBLIC_API_CREATE.toULong(),
            )
            return
        }

        val provider = HostShared.declaringOf(request.typeId)
        if (provider == null) {
            replyServiceError(
                event.source,
                event.correlation,
                "unknown shared type: ${request.typeId}",
                HostSubjects.PUBLIC_API_CREATE.toULong(),
            )
            return
        }

        val handle = HostShared.beginCreate(provider, request.typeId, event.source)
        val correlation = nextCorrelation()
        if (!pushToPlugin(
                pluginId = provider,
                kind = KEEL_EVENT_COMMAND.toInt(),
                subject = HostSubjects.PUBLIC_API_CREATE.toULong(),
                correlation = correlation,
                payload = ServiceWire.encode(
                    SharedCreateCommand.serializer(),
                    SharedCreateCommand(request.typeId, handle),
                ),
                source = event.source,
            )
        ) {
            HostShared.markClosed(handle)
            replyServiceError(
                event.source,
                event.correlation,
                "shared type provider offline: ${request.typeId}",
                HostSubjects.PUBLIC_API_CREATE.toULong(),
            )
            return
        }
        forwards[correlation] = Forward(
            callerId = event.source,
            callerCorrelation = event.correlation,
            providerId = provider,
            deadlineMs = nowMs() + debugTimeoutMs(SERVICE_TIMEOUT_MS),
            subject = HostSubjects.PUBLIC_API_CREATE.toULong(),
            createHandle = handle,
        )
    }

    /**
     * 共享流拉取：按句柄找到 owner，转一块数据回来。
     *
     * 这里不做 stream 校验 —— 会话号只在 owner 内有意义，由 owner 侧在 pull 时判定；
     * Host 只负责记录 caller 以便插件停用时清理。
     */
    private fun routeSharedStreamPull(event: HostEvent) {
        val request = try {
            ServiceWire.decode(
                SharedStreamPullRequest.serializer(),
                event.payload ?: ByteArray(0),
            )
        } catch (error: Throwable) {
            replyServiceError(
                event.source,
                event.correlation,
                "shared stream pull payload cannot be decoded: ${error.message}",
                HostSubjects.SHARED_STREAM_PULL.toULong(),
            )
            return
        }

        val entry = HostShared.entry(request.handle)
        if (entry == null) {
            replyServiceError(
                event.source,
                event.correlation,
                "shared object closed: ${request.handle}",
                HostSubjects.SHARED_STREAM_PULL.toULong(),
            )
            return
        }
        HostSharedStreams.record(request.handle, request.stream, entry.owner, event.source)

        val correlation = nextCorrelation()
        if (!pushToPlugin(
                pluginId = entry.owner,
                kind = KEEL_EVENT_COMMAND.toInt(),
                subject = HostSubjects.SHARED_STREAM_PULL.toULong(),
                correlation = correlation,
                payload = event.payload,
                source = event.source,
            )
        ) {
            replyServiceError(
                event.source,
                event.correlation,
                "shared stream owner offline: handle=${request.handle}",
                HostSubjects.SHARED_STREAM_PULL.toULong(),
            )
            return
        }
        forwards[correlation] = Forward(
            callerId = event.source,
            callerCorrelation = event.correlation,
            providerId = entry.owner,
            deadlineMs = nowMs() + debugTimeoutMs(SERVICE_TIMEOUT_MS),
            subject = HostSubjects.SHARED_STREAM_PULL.toULong(),
        )
    }

    /** 共享流关闭：移除记录并转给 owner；owner 已离线时直接确认。 */
    private fun routeSharedStreamClose(event: HostEvent) {
        val ref = try {
            ServiceWire.decode(SharedStreamRef.serializer(), event.payload ?: ByteArray(0))
        } catch (error: Throwable) {
            replyServiceError(
                event.source,
                event.correlation,
                "shared stream close payload cannot be decoded: ${error.message}",
                HostSubjects.SHARED_STREAM_CLOSE.toULong(),
            )
            return
        }
        HostSharedStreams.remove(ref.handle, ref.stream)

        val entry = HostShared.entry(ref.handle)
        if (entry == null) {
            sendReply(event.source, event.subject, event.correlation, payload = ByteArray(0))
            return
        }
        val correlation = nextCorrelation()
        if (!pushToPlugin(
                pluginId = entry.owner,
                kind = KEEL_EVENT_COMMAND.toInt(),
                subject = HostSubjects.SHARED_STREAM_CLOSE.toULong(),
                correlation = correlation,
                payload = event.payload,
                source = event.source,
            )
        ) {
            sendReply(event.source, event.subject, event.correlation, payload = ByteArray(0))
            return
        }
        forwards[correlation] = Forward(
            callerId = event.source,
            callerCorrelation = event.correlation,
            providerId = entry.owner,
            deadlineMs = nowMs() + debugTimeoutMs(SERVICE_TIMEOUT_MS),
            subject = HostSubjects.SHARED_STREAM_CLOSE.toULong(),
        )
    }

    /**
     * 链路控制帧：按 [CallSignal.callId] 把 PING / PONG / RST 转给对端。
     *
     * - 会话不存在时只对 PING 回 RST（让调用方尽快失败）；
     * - 对端不在线时对 PING 回 RST；
     * - RST 幂等，并沿 `parentCallId` 向下清理整棵子树。
     */
    private fun routeCallSignal(event: HostEvent) {
        val signal = try {
            ServiceWire.decode(CallSignal.serializer(), event.payload ?: ByteArray(0))
        } catch (error: Throwable) {
            Log.warn("链路控制帧无法解码：${error.message}", tag = "Shared")
            return
        }
        val subject = event.subject
        val session = HostCalls.get(signal.callId)
        if (session == null) {
            if (subject == HostSubjects.CALL_PING.toULong()) {
                sendCallSignal(
                    event.source,
                    HostSubjects.CALL_RST.toULong(),
                    signal.copy(reason = CallSignal.REASON_PEER_GONE),
                )
            }
            return
        }

        HostCalls.touch(signal.callId, nowMs())
        // 心跳也算会话存活：续租 Host 侧的转发记录，避免被 orphan TTL 清掉
        forwards.get(session.forwardCorrelation)?.let { it.deadlineMs = nowMs() + ORPHAN_TTL_MS }

        val peer = HostCalls.peerOf(session, event.source) ?: return

        if (subject == HostSubjects.CALL_RST.toULong()) {
            val affected = buildList {
                add(session)
                addAll(HostCalls.descendants(session.callId))
                if (signal.callId == signal.rootCallId) addAll(HostCalls.byRoot(signal.rootCallId))
            }.distinctBy { it.callId }

            affected.forEach { item ->
                val rst = CallSignal(
                    callId = item.callId,
                    rootCallId = item.rootCallId,
                    parentCallId = item.parentCallId,
                    reason = signal.reason,
                )
                // 两端都通知（幂等）；发送方自己不再重复收 RST
                listOf(item.caller, item.provider)
                    .filter { it != event.source && pluginInbox(it) != null }
                    .distinct()
                    .forEach { target ->
                        sendCallSignal(target, HostSubjects.CALL_RST.toULong(), rst)
                    }
                forwards.remove(item.forwardCorrelation)?.let { forward ->
                    forward.createHandle?.let { HostShared.markClosed(it) }
                    forward.initializationHandle?.let { HostShared.markClosed(it) }
                }
                HostCalls.close(item.callId)
            }
            return
        }

        if (pluginInbox(peer) == null) {
            if (subject == HostSubjects.CALL_PING.toULong()) {
                sendCallSignal(
                    event.source,
                    HostSubjects.CALL_RST.toULong(),
                    signal.copy(reason = CallSignal.REASON_PEER_GONE),
                )
            }
            return
        }
        forwardCallSignal(peer, event.source, subject, event.payload ?: ByteArray(0))
    }

    private fun forwardCallSignal(
        pluginId: ULong,
        source: ULong,
        subject: ULong,
        payload: ByteArray,
    ): Boolean =
        pushToPlugin(
            pluginId = pluginId,
            kind = KEEL_EVENT_COMMAND.toInt(),
            subject = subject,
            correlation = 0uL,
            payload = payload,
            source = source,
            timeoutMs = REPLY_PUSH_TIMEOUT_MS,
        )

    private fun sendCallSignal(pluginId: ULong, subject: ULong, signal: CallSignal) {
        forwardCallSignal(
            pluginId = pluginId,
            source = 0uL,
            subject = subject,
            payload = ServiceWire.encode(CallSignal.serializer(), signal),
        )
    }

    /** 带心跳的共享调用不再受 5s 限制；旧调用方仍用原来的兜底超时。 */
    private fun forwardBudget(callId: String): Long =
        if (callId.isEmpty()) debugTimeoutMs(SERVICE_TIMEOUT_MS) else ORPHAN_TTL_MS

    /** 把提供者的回包送回调用方；correlation 换回调用方当初发出去的值。 */
    private fun completeForward(forward: Forward, reply: HostEvent) {
        forward.callId?.let { HostCalls.close(it) }
        val createHandle = forward.createHandle
        if (createHandle != null) {
            completeCreate(forward, createHandle, reply)
            return
        }

        forward.initializationHandle?.let { handle ->
            if (reply.status == KEEL_OK.toInt()) HostShared.markOpen(handle)
            else HostShared.markClosed(handle)
        }
        pushForwardReply(forward, reply.subject, reply.status, reply.payload)
    }

    /** 构造回执：成功时补全句柄表并回 `SharedHandleReply`，失败时关闭占位句柄。 */
    private fun completeCreate(forward: Forward, handle: Long, reply: HostEvent) {
        if (reply.status != KEEL_OK.toInt()) {
            HostShared.markClosed(handle)
            pushForwardReply(forward, reply.subject, reply.status, reply.payload)
            return
        }
        val created = runCatching {
            ServiceWire.decode(SharedCreateReply.serializer(), reply.payload ?: ByteArray(0))
        }.getOrNull()
        if (created == null) {
            HostShared.markClosed(handle)
            replyServiceError(
                forward.callerId,
                forward.callerCorrelation,
                "shared create reply cannot be decoded",
                HostSubjects.PUBLIC_API_CREATE.toULong(),
            )
            return
        }
        HostShared.completeCreate(handle, created)
        pushForwardReply(
            forward,
            reply.subject,
            KEEL_OK.toInt(),
            ServiceWire.encode(SharedHandleReply.serializer(), SharedHandleReply(handle)),
        )
    }

    private fun pushForwardReply(
        forward: Forward,
        subject: ULong,
        status: Int,
        payload: ByteArray?,
    ) {
        val pushed = pushToPlugin(
            pluginId = forward.callerId,
            kind = KEEL_EVENT_COMPLETE.toInt(),
            subject = subject,
            correlation = forward.callerCorrelation,
            status = status,
            payload = payload,
            source = forward.providerId,
            timeoutMs = REPLY_PUSH_TIMEOUT_MS,
        )
        if (!pushed) {
            warnOnce("service-reply->${forward.callerId}", "调用方已离线或收件箱满，回包未能投递")
        }
    }

    /** 以错误信封回一条 COMPLETE，调用方会把它重建成 `KeelRemoteException`。 */
    private fun replyServiceError(
        callerId: ULong,
        correlation: ULong,
        message: String,
        subject: ULong = KEEL_SUBJECT_SERVICE_CALL.toULong(),
    ) {
        val payload = Json.encodeToString(
            KeelErrorPayload(
                plugin = "host",
                chain = listOf(KeelErrorEntry(type = "ServiceUnavailableException", message = message)),
            )
        ).encodeToByteArray()
        sendReply(
            callerId,
            subject,
            correlation,
            status = KEEL_ERR_FAILED.toInt(),
            payload = payload,
        )
    }

    /**
     * 插件停用 / 卸载时清掉与它相关的在途调用。
     *
     * 另起一半：向所有相关会话的对端发 RST，避免另一端继续等一个已经消失的插件。
     */
    fun dropPlugin(pluginId: ULong) {
        HostCalls.removePlugin(pluginId).forEach { session ->
            val callerGone = session.caller == pluginId
            val other = if (callerGone) session.provider else session.caller
            val reason = if (callerGone) {
                CallSignal.REASON_CALLER_GONE
            } else {
                CallSignal.REASON_PROVIDER_GONE
            }
            if (pluginInbox(other) != null) {
                sendCallSignal(
                    other,
                    HostSubjects.CALL_RST.toULong(),
                    CallSignal(
                        callId = session.callId,
                        rootCallId = session.rootCallId,
                        parentCallId = session.parentCallId,
                        reason = reason,
                    ),
                )
            }
            forwards.remove(session.forwardCorrelation)?.let { forward ->
                forward.createHandle?.let { HostShared.markClosed(it) }
                forward.initializationHandle?.let { HostShared.markClosed(it) }
            }
        }
        forwards.entries.removeAll { it.value.callerId == pluginId || it.value.providerId == pluginId }
        HostPluginIds.nameOf(pluginId)?.let(HostUiRegistry::clearPlugin)
        HostOutbound.cancelPlugin(pluginId)
    }

    /**
     * 插件 → Host 的业务请求 / 通知。
     *
     * correlation 为 0 视为单向通知（发完即弃）；非 0 回一条同 correlation 的 COMPLETE，
     * 失败时用 `KeelErrorPayload` 让插件侧重建异常。
     */
    private fun handleHostRequest(event: HostEvent) {
        // 插件间请求不能立即回包：先转发，等提供方回 COMPLETE 再换 correlation 带回
        if (event.subject == HostSubjects.MESSAGE_REQUEST.toULong()) {
            routeMessageRequest(event)
            return
        }
        // 共享对象调用同样要按句柄转发，不能在 Host 本地作答
        if (event.subject == HostSubjects.SHARED_CALL.toULong()) {
            routeSharedCall(event)
            return
        }
        // UI RPC：WebView 壳插件 → Host → 目标插件，由目标插件异步回包
        if (event.subject == HostSubjects.UI_CALL.toULong()) {
            routeUiCall(event)
            return
        }
        // 远程构造要等提供者实例化，回执里才有句柄
        if (event.subject == HostSubjects.PUBLIC_API_CREATE.toULong()) {
            routeSharedCreate(event)
            return
        }
        // 共享流的拉取 / 关闭同样按句柄转发给 owner
        if (event.subject == HostSubjects.SHARED_STREAM_PULL.toULong()) {
            routeSharedStreamPull(event)
            return
        }
        if (event.subject == HostSubjects.SHARED_STREAM_CLOSE.toULong()) {
            routeSharedStreamClose(event)
            return
        }
        // 链路控制面：PING / PONG / RST 只带 callId，由会话表找回对端
        if (event.subject == HostSubjects.CALL_PING.toULong() ||
            event.subject == HostSubjects.CALL_PONG.toULong() ||
            event.subject == HostSubjects.CALL_RST.toULong()
        ) {
            routeCallSignal(event)
            return
        }
        // 出站拉取是长轮询：回包由 HostOutbound 的协程发出，不能在泵线程上等
        if (event.subject == HostSubjects.HTTP_UPLOAD_PUSH.toULong()) {
            HostOutbound.pushUpload(event.source, event.subject, event.correlation, event.payload)
            return
        }
        if (event.subject == HostSubjects.HTTP_FETCH_PULL.toULong()) {
            val request = runCatching {
                decodePayload(HttpFetchPullRequest.serializer(), event.payload, "出站拉取")
            }.getOrNull()
            if (request == null) {
                HostOutbound.failFetch(
                    event.source,
                    event.subject,
                    event.correlation,
                    "出站拉取载荷非法",
                )
            } else {
                HostOutbound.pullFetch(event.source, event.subject, event.correlation, request.streamId)
            }
            return
        }
        if (event.subject == HostSubjects.HTTP_WS_PULL.toULong()) {
            val request = runCatching {
                decodePayload(HttpWsPullRequest.serializer(), event.payload, "出站 WebSocket 拉取")
            }.getOrNull()
            if (request == null) {
                replyTo(
                    event.source, event.subject, event.correlation,
                    HttpWsPullWire.encode(
                        HttpWsPullReply(eof = true, error = true, message = "出站 WebSocket 拉取载荷非法"),
                    ),
                )
            } else {
                HostOutbound.pullWs(event.source, event.subject, event.correlation, request.streamId)
            }
            return
        }

        val oneWay = event.correlation == 0uL
        val result = runCatching { dispatchHostSubject(event.source, event.subject, event.payload) }
        result.exceptionOrNull()?.let { error ->
            Log.warn(
                "Host 请求处理失败（subject=${event.subject}）：${error.message}",
                tag = "Host",
            )
        }
        if (oneWay) return

        if (result.isSuccess) {
            sendReply(event.source, event.subject, event.correlation, payload = result.getOrThrow())
            return
        }

        val error = result.exceptionOrNull() ?: IllegalStateException("unknown host request error")
        val payload = Json.encodeToString(
            KeelErrorPayload(
                plugin = "host",
                chain = listOf(
                    KeelErrorEntry(
                        type = error::class.simpleName ?: "Throwable",
                        message = error.message.orEmpty(),
                    )
                ),
            )
        ).encodeToByteArray()
        sendReply(
            event.source,
            event.subject,
            event.correlation,
            status = KEEL_ERR_FAILED.toInt(),
            payload = payload,
        )
    }

    /**
     * 回一条 COMPLETE。
     *
     * 回包不能静默丢：队列满时等 [REPLY_PUSH_TIMEOUT_MS]，仍失败就告警，
     * 调用方会看到超时而不是「已成功」。
     */
    internal fun sendReply(
        pluginId: ULong,
        subject: ULong,
        correlation: ULong,
        status: Int = KEEL_OK.toInt(),
        payload: ByteArray? = null,
    ) {
        val pushed = pushToPlugin(
            pluginId = pluginId,
            kind = KEEL_EVENT_COMPLETE.toInt(),
            subject = subject,
            correlation = correlation,
            status = status,
            payload = payload,
            timeoutMs = REPLY_PUSH_TIMEOUT_MS,
        )
        if (!pushed) {
            warnOnce(
                "reply->$pluginId",
                "回包未能投递（subject=$subject，${pluginInboxStats(pluginId)}）",
            )
        }
    }

    /**
     * 由异步协程回一条 COMPLETE。
     *
     * 与 [sendReply] 相同，但显式暴露给长轮询 / 出站网络等非泵线程使用；
     * 队列推送本身是线程安全的。
     */
    internal fun replyTo(
        pluginId: ULong,
        subject: ULong,
        correlation: ULong,
        payload: ByteArray?,
        status: Int = KEEL_OK.toInt(),
    ) {
        // 调用方可能在任意协程线程：只做线程安全的 push，不碰泵线程的 warnOnce 表
        val pushed = pushToPlugin(
            pluginId = pluginId,
            kind = KEEL_EVENT_COMPLETE.toInt(),
            subject = subject,
            correlation = correlation,
            status = status,
            payload = payload,
            timeoutMs = REPLY_PUSH_TIMEOUT_MS,
        )
        if (!pushed) {
            Log.warn(
                "异步回包未能投递（subject=$subject，${pluginInboxStats(pluginId)}）",
                tag = "EventBus",
            )
        }
    }

    /** 处理 UI 页面登记 / 注销通知；启动等待期与正常运行期共用。 */
    private fun handleUiPageNotification(source: ULong, subject: Long, payload: ByteArray) {
        val pluginId = HostPluginIds.nameOf(source) ?: run {
            Log.warn("UI 页面通知来自未登记插件 source=$source", tag = "UI")
            return
        }
        try {
            when (subject) {
                HostSubjects.UI_PAGE_REGISTER -> {
                    val page = ServiceWire.decode(UiPage.serializer(), payload)
                    HostUiRegistry.register(pluginId, page)
                    Log.debug("UI 页面已登记：$pluginId/${page.id} (${page.title})", tag = "UI")
                }

                HostSubjects.UI_PAGE_UNREGISTER -> {
                    val request = ServiceWire.decode(UiPageUnregisterRequest.serializer(), payload)
                    HostUiRegistry.unregister(pluginId, request.pageId)
                    Log.debug("UI 页面已注销：$pluginId/${request.pageId ?: "*"}", tag = "UI")
                }
            }
        } catch (err: Throwable) {
            Log.warn("UI 页面通知处理失败（subject=$subject）：${err.message}", tag = "UI")
        }
    }

    /**
     * UI RPC：把页面请求转发给目标插件，由目标插件的 Worker 在协程里执行并回包。
     *
     * 找不到目标 / 离线时 Host 直接合成一个 `UiCallReply(ok=false)`，让调用方拿到统一信封。
     */
    private fun routeUiCall(event: HostEvent) {
        val request = try {
            UiWire.decodeRequest(event.payload ?: ByteArray(0))
        } catch (err: Throwable) {
            replyUiCall(
                event,
                UiCallReply(
                    callId = "",
                    ok = false,
                    error = UiError(400, "UI RPC 请求解码失败：${err.message}"),
                ),
            )
            return
        }
        val target = HostPluginIds.idOf(request.pluginId)
        if (target == null || pluginInbox(target) == null) {
            replyUiCall(
                event,
                UiCallReply(
                    callId = request.callId,
                    ok = false,
                    error = UiError(404, "目标插件不在线：${request.pluginId}"),
                ),
            )
            return
        }
        val correlation = nextCorrelation()
        if (!pushToPlugin(
                pluginId = target,
                kind = KEEL_EVENT_COMMAND.toInt(),
                subject = HostSubjects.UI_CALL.toULong(),
                correlation = correlation,
                payload = event.payload ?: ByteArray(0),
                source = event.source,
            )
        ) {
            replyUiCall(
                event,
                UiCallReply(
                    callId = request.callId,
                    ok = false,
                    error = UiError(503, "目标插件收件箱不可用：${request.pluginId}"),
                ),
            )
            return
        }
        forwards[correlation] = Forward(
            callerId = event.source,
            callerCorrelation = event.correlation,
            providerId = target,
            deadlineMs = nowMs() + debugTimeoutMs(SERVICE_TIMEOUT_MS),
            subject = HostSubjects.UI_CALL.toULong(),
        )
    }

    private fun replyUiCall(event: HostEvent, reply: UiCallReply) {
        if (event.correlation == 0uL) return
        sendReply(
            event.source,
            HostSubjects.UI_CALL.toULong(),
            event.correlation,
            payload = UiWire.encodeReply(reply),
        )
    }

    /** 内置 subject 的实现；后续的 Storage 等加在这里。 */
    private fun dispatchHostSubject(source: ULong, subject: ULong, payload: ByteArray?): ByteArray =
        when (subject.toLong()) {
            HostSubjects.UI_PAGE_REGISTER -> {
                handleUiPageNotification(source, subject.toLong(), payload ?: ByteArray(0))
                ByteArray(0)
            }

            HostSubjects.UI_PAGE_UNREGISTER -> {
                handleUiPageNotification(source, subject.toLong(), payload ?: ByteArray(0))
                ByteArray(0)
            }

            HostSubjects.UI_PAGES_LIST -> ServiceWire.encode(
                UiPagesReply.serializer(),
                UiPagesReply(HostUiRegistry.snapshot()),
            )

            HostSubjects.PERMISSION_CATALOG -> ServiceWire.encode(
                PermissionCatalogReply.serializer(),
                PermissionCatalogReply(HostPermissionCatalog.snapshot()),
            )

            HostSubjects.CONFIG_READ -> {
                val request = decodePayload(ConfigReadRequest.serializer(), payload, "配置读取")
                ServiceWire.encode(ConfigReadReply.serializer(), HostConfigs.read(source, request))
            }

            HostSubjects.CONFIG_WRITE -> {
                val request = decodePayload(ConfigWriteRequest.serializer(), payload, "配置写入")
                ServiceWire.encode(ConfigDocReply.serializer(), HostConfigs.write(source, request))
            }

            HostSubjects.STORAGE -> {
                val request = decodeFramePayload(payload, "存储请求") { StorageWire.decodeRequest(it) }
                val data = when (request.op) {
                    StorageOp.READ -> HostStorage.read(source, request.path)
                    StorageOp.WRITE -> {
                        HostStorage.write(source, request.path, request.data ?: ByteArray(0))
                        null
                    }

                    StorageOp.DELETE -> {
                        HostStorage.delete(source, request.path)
                        null
                    }
                }
                StorageWire.encodeReply(StorageReply(data))
            }

            HostSubjects.HTTP_BODY -> {
                val request = decodePayload(HttpBodyRequest.serializer(), payload, "请求体分块")
                val chunk = HostRequestBodies.read(source, request.streamId)
                HttpBodyWire.encode(chunk.bytes, chunk.eof, chunk.pending)
            }

            HostSubjects.WS_SEND -> {
                val request = decodeFramePayload(payload, "WebSocket 发送") { WsSendWire.decode(it) }
                HostWebSockets.send(request)
                ByteArray(0)
            }

            HostSubjects.RESOURCE_REGISTER -> {
                val registration = decodePayload(
                    ResourceRegistration.serializer(),
                    payload,
                    "资源挂载注册",
                )
                HostSites.registerProgrammatic(source, registration)
                ByteArray(0)
            }

            HostSubjects.HTTP_FETCH_OPEN -> {
                val request = decodePayload(HttpFetchRequest.serializer(), payload, "出站请求")
                ServiceWire.encode(
                    HttpFetchOpenReply.serializer(),
                    HttpFetchOpenReply(HostOutbound.openFetch(source, request)),
                )
            }

            HostSubjects.HTTP_FETCH_CLOSE -> {
                val request = decodePayload(HttpFetchCloseRequest.serializer(), payload, "出站请求关闭")
                HostOutbound.closeFetch(source, request.streamId)
                ByteArray(0)
            }

            HostSubjects.HTTP_WS_OPEN -> {
                val request = decodePayload(HttpWsOpenRequest.serializer(), payload, "出站 WebSocket")
                ServiceWire.encode(
                    HttpWsOpenReply.serializer(),
                    HttpWsOpenReply(HostOutbound.openWs(source, request)),
                )
            }

            HostSubjects.HTTP_WS_SEND -> {
                val request = decodeFramePayload(payload, "出站 WebSocket 发送") {
                    HttpWsSendWire.decode(it)
                }
                HostOutbound.sendWs(source, request)
                ByteArray(0)
            }

            HostSubjects.HTTP_WS_CLOSE -> {
                val request = decodePayload(HttpWsCloseRequest.serializer(), payload, "出站 WebSocket 关闭")
                HostOutbound.closeWs(source, request)
                ByteArray(0)
            }

            HostSubjects.AUTH_INVALIDATE -> {
                val request = decodeInvalidate(payload)
                HostAuth.invalidateAuthentication(request?.token, request?.userId)
                ByteArray(0)
            }

            HostSubjects.AUTHZ_INVALIDATE -> {
                val request = decodeInvalidate(payload)
                HostAuth.invalidateAuthorization(request?.userId)
                ByteArray(0)
            }

            HostSubjects.CLASSPATH -> {
                val request = decodePayload(ClasspathRequest.serializer(), payload, "资源读取")
                val namespace = request.pluginId
                    ?: HostPluginIds.nameOf(source)
                    ?: throw IllegalArgumentException("插件 $source 没有登记资源命名空间")
                val classpath = HostPlugins.classpathOf(namespace)
                    ?: throw IllegalArgumentException("插件资源不存在：$namespace")
                ClasspathWire.encode(
                    when (request.op) {
                        ClasspathOp.READ -> ClasspathReply(bytes = classpath.read(request.path))
                        ClasspathOp.EXISTS -> ClasspathReply(exists = classpath.exists(request.path))
                        ClasspathOp.LIST -> ClasspathReply(entries = classpath.list(request.path))
                    },
                )
            }

            HostSubjects.CACHE_DIR -> ServiceWire.encode(
                CacheDirReply.serializer(),
                CacheDirReply(
                    PluginResources.cacheDir(source)
                        ?: throw IllegalStateException("插件 $source 尚未分配资源目录")
                ),
            )

            HostSubjects.DATA_DIR -> ServiceWire.encode(
                DataDirReply.serializer(),
                DataDirReply(
                    HostStorage.dataDir(source)
                        ?: throw IllegalStateException("插件 $source 尚未登记数据命名空间")
                ),
            )

            HostSubjects.PLUGIN_INFO -> ServiceWire.encode(
                PluginMetadata.serializer(),
                HostPlugins.manifestOf(source)?.toMetadata()
                    ?: throw IllegalStateException("插件 $source 没有对应的 plugin.json"),
            )

            HostSubjects.STATS_SNAPSHOT -> ServiceWire.encode(
                HostStatsSnapshot.serializer(),
                runBlocking { HostMetrics.statsSnapshot() },
            )

            HostSubjects.STATS_SERIES -> {
                val range = payload?.decodeToString()?.trim().orEmpty().ifEmpty { "1h" }
                ServiceWire.encode(
                    HostSeries.serializer(),
                    runBlocking { HostMetrics.series(range) },
                )
            }

            HostSubjects.MATERIALIZE -> {
                val request = decodePayload(MaterializeRequest.serializer(), payload, "资源物化")
                ServiceWire.encode(
                    MaterializeReply.serializer(),
                    MaterializeReply(PluginResources.materialize(source, request.path)),
                )
            }

            HostSubjects.LOG_SUBSCRIBE -> {
                val request = decodePayload(LogSubscribeRequest.serializer(), payload, "日志订阅")
                ServiceWire.encode(
                    LogSubscribeReply.serializer(),
                    LogHub.subscribe(source, request.startId),
                )
            }

            HostSubjects.LOG_FETCH -> {
                val request = decodePayload(LogFetchRequest.serializer(), payload, "日志拉取")
                if (!LogHub.owns(source, request.subscriptionId)) {
                    throw IllegalArgumentException("日志订阅 ${request.subscriptionId} 不属于插件 $source")
                }
                ServiceWire.encode(
                    LogPage.serializer(),
                    HostLogSource.page(request.cursor, request.maxEntries, request.format),
                )
            }

            HostSubjects.LOG_UNSUBSCRIBE -> {
                val request = decodePayload(LogUnsubscribeRequest.serializer(), payload, "日志退订")
                LogHub.unsubscribe(request.subscriptionId)
                ByteArray(0)
            }

            HostSubjects.LOG_GET -> {
                val request = decodePayload(LogGetRequest.serializer(), payload, "日志查询")
                ServiceWire.encode(
                    LogGetReply.serializer(),
                    LogGetReply(LogArchive.get(request.id)),
                )
            }

            HostSubjects.MESSAGE_POST -> routeMessagePost(source, payload)

            HostSubjects.SCRIPT_LOAD -> {
                val request = decodePayload(ScriptLoadRequest.serializer(), payload, "脚本装载")
                ServiceWire.encode(
                    ScriptLoadReply.serializer(),
                    ScriptHost.load(source, ownerNameOf(source), request),
                )
            }

            HostSubjects.SCRIPT_LOAD_MODULE -> {
                val request = decodePayload(ScriptModuleRequest.serializer(), payload, "脚本模块登记")
                ScriptHost.loadModule(ownerNameOf(source), request)
                ByteArray(0)
            }

            HostSubjects.SCRIPT_LIST -> ServiceWire.encode(
                ScriptListReply.serializer(),
                ScriptHost.list(source, ownerNameOf(source)),
            )

            HostSubjects.SCRIPT_UNLOAD -> {
                val request = decodePayload(ScriptUnloadRequest.serializer(), payload, "脚本卸载")
                ScriptHost.unload(source, ownerNameOf(source), request.handle)
                ByteArray(0)
            }

            HostSubjects.SCRIPT_MIDDLEWARE_REGISTER -> {
                val request = decodePayload(
                    ScriptMiddlewareRequest.serializer(),
                    payload,
                    "脚本中间件注册",
                )
                val spec = request.spec
                    ?: throw IllegalArgumentException("脚本中间件注册缺少 spec")
                ScriptHost.registerMiddleware(
                    source,
                    ownerNameOf(source),
                    request.handle.toULong(),
                    spec,
                )
                ByteArray(0)
            }

            HostSubjects.SCRIPT_MIDDLEWARE_UNREGISTER -> {
                val request = decodePayload(
                    ScriptMiddlewareRequest.serializer(),
                    payload,
                    "脚本中间件注销",
                )
                ScriptHost.unregisterMiddleware(source, request.handle)
                ByteArray(0)
            }

            HostSubjects.PUBLIC_API_DECLARE -> {
                val request = decodePayload(PublicApiDeclareRequest.serializer(), payload, "共享类型声明")
                HostShared.declare(source, request.types)
                ByteArray(0)
            }

            HostSubjects.PUBLIC_API_RELEASE -> {
                val ref = decodePayload(SharedRef.serializer(), payload, "共享对象释放")
                HostShared.release(source, ref.handle)
                ByteArray(0)
            }

            HostSubjects.PUBLIC_API_REGISTER -> {
                val request = decodePayload(SharedRegistration.serializer(), payload, "共享对象登记")
                val handle = HostShared.register(source, request)
                ServiceWire.encode(SharedHandleReply.serializer(), SharedHandleReply(handle))
            }

            HostSubjects.PUBLIC_API_SINGLETON -> {
                val typeId = payload?.decodeToString() ?: throw IllegalArgumentException("单例查询缺少 typeId")
                val handle = HostShared.singleton(typeId)
                    ?: throw IllegalStateException("类型 $typeId 没有登记单例")
                ServiceWire.encode(SharedHandleReply.serializer(), SharedHandleReply(handle))
            }

            HostSubjects.DEBUG_MODULE ->
                (HostPluginIds.nameOf(source)
                    ?: throw IllegalStateException("插件 $source 尚未登记 manifest id"))
                    .encodeToByteArray()

            HostSubjects.CONSOLE_INPUT -> {
                // 与真实 stdin 完全同构：一行一条，空行直接丢弃
                val line = payload?.decodeToString().orEmpty().trimEnd('\r', '\n')
                if (line.isNotEmpty()) HostConsole.inject(line)
                ByteArray(0)
            }

            HostSubjects.SSE_BROADCAST -> {
                val request = decodePayload(SseBroadcastRequest.serializer(), payload, "SSE 广播")
                // 授权判定可能反向请求授权插件，必须离开泵线程，否则会自己等自己
                HostSse.broadcastAsync(
                    event = request.event,
                    data = request.data,
                    toUserId = request.userId,
                ) { userId ->
                    val permission = request.permission
                    permission == null || HostAuth.authorize(userId, listOf(permission))
                }
                ByteArray(0)
            }

            else -> error("Host 没有该 subject 的处理器：$subject")
        }

    /** 脚本相关 subject 需要一个稳定的 owner 名（manifest id）。 */
    private fun ownerNameOf(pluginId: ULong): String =
        HostPluginIds.nameOf(pluginId)
            ?: throw IllegalStateException("插件 $pluginId 尚未登记 manifest id")

    /** 解码业务请求载荷；缺失或格式错误时抛带上下文的异常，由错误信封回给插件。 */
    private fun <T> decodePayload(serializer: KSerializer<T>, payload: ByteArray?, what: String): T {
        val bytes = payload ?: throw IllegalArgumentException("$what 缺少载荷")
        return try {
            ServiceWire.decode(serializer, bytes)
        } catch (e: Throwable) {
            throw IllegalArgumentException("$what 载荷无法解码：${e.message}", e)
        }
    }

    /** 解码手写帧载荷（CBOR 控制字段 + 原始字节段）；缺失或格式错误时抛带上下文的异常。 */
    private fun <T> decodeFramePayload(payload: ByteArray?, what: String, decode: (ByteArray) -> T): T {
        val bytes = payload ?: throw IllegalArgumentException("$what 缺少载荷")
        return try {
            decode(bytes)
        } catch (e: Throwable) {
            throw IllegalArgumentException("$what 载荷无法解码：${e.message}", e)
        }
    }

    /** 失效通知解不出来时按「全部失效」处理，宁可多查一次也不能留下旧权限。 */
    private fun decodeInvalidate(payload: ByteArray?): InvalidateRequest? =
        payload?.takeIf { it.isNotEmpty() }?.let { bytes ->
            runCatching { ServiceWire.decode(InvalidateRequest.serializer(), bytes) }
                .onFailure { Log.warn("缓存失效通知无法解码：${it.message}", tag = "Host") }
                .getOrNull()
        }

    /**
     * 处理与当前同步等待无关的事件：日志、注册、插件间调用、其它请求的回包。
     *
     * 运行期 HTTP 线程提交的请求回包可能和启动 / 控制台请求交错，
     * 同步等待循环必须把它们交给这里；漏掉会丢回包，表现为请求超时。
     *
     * @return true 表示事件已被消费
     */
    fun handleAsync(event: HostEvent): Boolean {
        if (event.kind == KEEL_EVENT_LOG.toInt()) {
            handleLogEvent(event)
            return true
        }
        if (event.kind == KEEL_EVENT_COMPLETE.toInt()) {
            val request = pending.remove(event.correlation)
            if (request != null) {
                request.reply.complete(event)
                return true
            }
            val forward = forwards.remove(event.correlation)
            if (forward != null) {
                completeForward(forward, event)
                return true
            }
        }
        if (event.kind == KEEL_EVENT_COMMAND.toInt() && event.target == 0uL) {
            // 其余业务 subject 是插件 → Host 的请求；协议 subject 交给 handleSnapshot / 告警
            if (event.subject >= BUSINESS_SUBJECT_MIN) {
                handleHostRequest(event)
                return true
            }
        }
        return handleSnapshot(event)
    }

    private fun dispatchIncoming() {
        while (true) {
            val request = incoming.tryReceive().getOrNull() ?: break
            start(request)
        }
    }

    private fun start(request: HostRequest) {
        // correlation 可能已经在 request() 里定好（要用于调试拼栈），这里只补漏
        val correlation = if (request.correlation != 0uL) request.correlation else nextCorrelation()
        request.correlation = correlation
        request.deadlineMs = nowMs() + request.timeoutMs

        // HARD 水位：先不做无意义的投递与等待，直接让调用方快速失败（Host 回 503 / 504）。
        // 控制面与在途回包不经过这里，仍然优先。
        val stats = pluginInboxStats(request.pluginId)
        if (stats != null && stats.saturated) {
            warnOnce("hard->${request.pluginId}", "插件收件箱达到 HARD 水位（$stats），拒绝新请求")
            request.reply.complete(null)
            return
        }
        if (stats != null && stats.high) {
            warnOnce("high->${request.pluginId}", "插件收件箱达到 HIGH 水位（$stats），新请求将排队")
        }

        val pushed = pushToPlugin(
            pluginId = request.pluginId,
            kind = KEEL_EVENT_COMMAND.toInt(),
            subject = request.subject,
            correlation = correlation,
            payload = request.payload,
            timeoutMs = FORWARD_PUSH_TIMEOUT_MS,
        )
        if (!pushed) {
            warnOnce(
                "start-failed->${request.pluginId}",
                "请求未能投递（subject=${request.subject}，${pluginInboxStats(request.pluginId)}）",
            )
            request.reply.complete(null)
            return
        }
        pending[correlation] = request
    }

    /** 清理超时请求；回包晚于 deadline 时也会被丢弃。 */
    private fun expireRequests() {
        val now = nowMs()
        if (pending.isNotEmpty()) {
            val expired = pending.filterValues { it.deadlineMs <= now }.keys.toList()
            expired.forEach { correlation -> pending.remove(correlation)?.reply?.complete(null) }
        }
        if (forwards.isNotEmpty()) {
            val expired = forwards.filterValues { it.deadlineMs <= now }.keys.toList()
            expired.forEach { correlation ->
                val forward = forwards.remove(correlation) ?: return@forEach
                // 半成品（构造 / 初始化）没有成功回执，超时后不再对外可用
                forward.createHandle?.let { HostShared.markClosed(it) }
                forward.initializationHandle?.let { HostShared.markClosed(it) }
                forward.callId?.let { HostCalls.close(it) }
                val reason =
                    if (forward.subject == KEEL_SUBJECT_MESSAGE.toULong()) "message timed out"
                    else "service call timed out"
                replyServiceError(
                    forward.callerId,
                    forward.callerCorrelation,
                    reason,
                    forward.subject,
                )
            }
        }
    }

    private fun nowMs(): Long = clock.elapsedNow().inWholeMilliseconds

    /**
     * Host 向插件发起一次同步请求，返回完整回包。
     *
     * 只在启动阶段或控制台（都在主线程 / 泵线程上）使用；运行期请用 [request]。
     *
     * @return null 表示超时、目标不在线或队列拒收
     */
    fun requestPluginEvent(
        pluginId: ULong,
        subject: ULong,
        payload: ByteArray? = null,
        timeoutMs: UInt = 2000u,
    ): HostEvent? {
        val bridge = Debug.enterBridge(Log.site())
        try {
            val correlation = nextCorrelation()
            // 这里是真的阻塞等待：把本线程的栈快照发给 IDE，插件命中时接在下面
            Debug.requestStart(correlation.toLong(), null)
            if (!pushToPlugin(
                    pluginId = pluginId,
                    kind = KEEL_EVENT_COMMAND.toInt(),
                    subject = subject,
                    correlation = correlation,
                    payload = payload,
                )
            ) {
                return null
            }

            val mark = TimeSource.Monotonic.markNow()
            val timeout = debugTimeoutMs(timeoutMs.toLong()).milliseconds
            while (true) {
                val remaining = timeout - mark.elapsedNow()
                if (remaining <= 0.milliseconds) return null

                val event = popHostEvent(remaining.inWholeMilliseconds.toUInt()) ?: return null
                // 先认自己的回包，再交给通用处理（否则会被 handleAsync 当成其它请求的回包吞掉）
                if (event.kind == KEEL_EVENT_COMPLETE.toInt() && event.correlation == correlation) return event
                if (handleAsync(event)) continue
                warnOnce("kind=${event.kind}->${event.target}", "请求期间收到无关事件")
            }
        } finally {
            Debug.exitBridge(bridge)
        }
    }

    /**
     * 只关心成功与否的同步请求；内部复用 [requestPluginEvent]。
     *
     * @return true 表示插件回了 `KEEL_OK`
     */
    fun requestPlugin(pluginId: ULong, subject: ULong, timeoutMs: UInt = 2000u): Boolean =
        requestPluginEvent(pluginId, subject, null, timeoutMs)?.status == KEEL_OK.toInt()
}
