package moe.lolosia.keel.host.plugin

import kotlin.concurrent.Volatile
import kotlinx.cinterop.*
import moe.lolosia.keel.abi.c.*

/** 与插件 inbox 同量级：覆盖启动、关闭与少量回投事件。 */
private const val HOST_INBOX_CAPACITY = 256u

private val hostInbox: CPointer<KeelQueue> =
    keel_queue_create(HOST_INBOX_CAPACITY) ?: error("创建 Host 收件箱失败")

/**
 * plugin_id → 插件 inbox；启动成功后登记，关闭前移除。
 *
 * 出站 HTTP 等异步协程会从非泵线程读取，所以用不可变快照 + 原子替换，
 * 避免与启动 / 停用时的写操作发生数据竞争。
 */
@Volatile
private var pluginInboxes: Map<ULong, CPointer<KeelQueue>> = emptyMap()

internal fun registerPluginInbox(pluginId: ULong, inbox: CPointer<KeelQueue>) {
    pluginInboxes = pluginInboxes + (pluginId to inbox)
}

internal fun unregisterPluginInbox(pluginId: ULong) {
    pluginInboxes = pluginInboxes - pluginId
}

internal fun pluginInbox(pluginId: ULong): CPointer<KeelQueue>? = pluginInboxes[pluginId]

/**
 * 队列统计快照。
 *
 * C 侧在队列互斥量内读取，因此 [count] / [peak] 与 push / pop 不会撕裂；
 * [load] 是当前水位，[saturated] 是 HARD 档（≥85%）。
 */
internal class InboxStats(
    val capacity: UInt,
    val count: UInt,
    val peak: UInt,
    val enqueued: ULong,
    val dequeued: ULong,
    val rejected: ULong,
    val waitMicros: ULong,
) {
    val load: Double get() = if (capacity == 0u) 0.0 else count.toDouble() / capacity.toDouble()

    /** HARD 水位：新请求应被拒绝，只保留在途回包。 */
    val saturated: Boolean get() = capacity != 0u && count.toULong() * 100uL >= capacity.toULong() * 85uL

    /** HIGH 水位：正常投递但需要告警。 */
    val high: Boolean get() = capacity != 0u && count.toULong() * 100uL >= capacity.toULong() * 50uL

    override fun toString(): String =
        "count=$count/$capacity peak=$peak enqueued=$enqueued dequeued=$dequeued " +
            "rejected=$rejected wait=${waitMicros / 1000uL}ms"
}

private fun statsOf(queue: CPointer<KeelQueue>): InboxStats? = memScoped {
    val stats = alloc<KeelQueueStats>()
    if (keel_queue_stats(queue, stats.ptr) != KEEL_OK) return@memScoped null
    InboxStats(
        capacity = stats.capacity,
        count = stats.count,
        peak = stats.peak,
        enqueued = stats.enqueued,
        dequeued = stats.dequeued,
        rejected = stats.rejected,
        waitMicros = stats.wait_micros,
    )
}

/** Host 收件箱（插件 → Host）的当前水位。 */
internal fun hostInboxStats(): InboxStats? = statsOf(hostInbox)

/** 某个插件的收件箱（Host → 插件）的当前水位；插件不在线时返回 null。 */
internal fun pluginInboxStats(pluginId: ULong): InboxStats? = pluginInbox(pluginId)?.let(::statsOf)

/**
 * 唤醒 Host 泵线程：投一条无载荷的 WAKE 事件，让阻塞中的 pop 立刻返回。
 *
 * 供 Ktor 等外部线程在提交请求后调用；事件本身不代表业务。
 */
internal fun wakeHostPump() {
    memScoped {
        val event = alloc<KeelEvent>()
        keel_event_init(event.ptr)
        event.size = sizeOf<KeelEvent>().toUInt()
        event.kind = KEEL_EVENT_COMMAND.toUShort()
        event.source = 0uL
        event.target = 0uL
        event.subject = KEEL_SUBJECT_WAKE.toULong()
        keel_queue_push(hostInbox, event.ptr, 0u)
    }
}

/**
 * 向已登记的插件投递一条事件。
 *
 * 载荷由 Host 自己的 CRT 分配并挂上默认 release；队列拒收时在这里归还。
 *
 * [timeoutMs] 是队列满时的等待上限：回包 / 控制面用较大的值，普通转发用小值，
 * 0 表示不等待。默认由调用方按事件类别显式指定，避免「满了就静默丢」。
 *
 * @return false 表示目标不在线，或队列已满 / 已关闭
 */
internal fun pushToPlugin(
    pluginId: ULong,
    kind: Int,
    subject: ULong,
    correlation: ULong,
    status: Int = KEEL_OK.toInt(),
    payload: ByteArray? = null,
    source: ULong = 0uL,
    timeoutMs: UInt = 0u,
): Boolean {
    val inbox = pluginInbox(pluginId) ?: return false

    val bytes = payload?.takeIf { it.isNotEmpty() }
    val buffer = bytes?.let { data -> keel_payload_alloc(data.size.toUInt()) ?: return false }
    if (buffer != null) {
        bytes.usePinned { keel_payload_copy(buffer, it.addressOf(0), bytes.size.toUInt()) }
    }

    val pushed = memScoped {
        val event = alloc<KeelEvent>()
        keel_event_init(event.ptr)
        event.size = sizeOf<KeelEvent>().toUInt()
        event.kind = kind.toUShort()
        event.source = source
        event.target = pluginId
        event.correlation = correlation
        event.subject = subject
        event.status = status
        event.payload = buffer
        event.payload_size = (bytes?.size ?: 0).toUInt()
        if (buffer != null) {
            keel_event_set_default_release(event.ptr)
        }
        keel_queue_push(inbox, event.ptr, timeoutMs) == KEEL_OK
    }

    if (!pushed && buffer != null) {
        memScoped {
            val event = alloc<KeelEvent>()
            event.payload = buffer
            event.payload_size = bytes.size.toUInt()
            keel_event_release_default(null, event.ptr)
        }
    }
    return pushed
}

/**
 * Host 侧 ABI 端点：一份 `KeelHostApi` + 一个进程内收件箱。
 *
 * 每个二进制各带一份 `keel_queue_*` 实现，但队列结构布局一致，插件可以往这个
 * 队列里 push；队列只按值搬运 `KeelEvent`，不接管载荷所有权。
 */
internal val hostAbi: CPointer<KeelHostApi> = nativeHeap.alloc<KeelHostApi>().also { api ->
    api.abi_version = KEEL_ABI_VERSION
    api.struct_size = sizeOf<KeelHostApi>().toUInt()
    api.host_id = 0uL
    // 普通指针，插件在自己的 Worker 线程上只读，不进入 Host 运行时
    api.host_inbox = hostInbox
    // 句柄表由 C shim 实现：函数指针只做纯 C 的引用计数与 DISPOSE 投递
    keel_host_api_init_handles(api.ptr)
    // database 能力由 HostCapabilities 在启动时填；没有安装能力包时保持 null
    api.database = null
    api.database_handle = null
    api.database_dialect = null
    api.database_features = null
    api.database_feature_count = 0u
    api.databases = null
    api.database_count = 0u
    // 脚本能力由 HostCapabilities 在启动时填；没有安装能力包时保持 null
    api.script_lua = null
    api.script_js = null
}.ptr

/** 方言与能力标签的稳定副本：插件运行期间一直有效，撤销时释放。 */
private var databaseDialectValue: CPointer<ByteVar>? = null
private var databaseFeaturesArray: CPointer<CPointerVar<ByteVar>>? = null
private var databaseFeaturesValues: List<CPointer<ByteVar>> = emptyList()

private fun stableCString(value: String): CPointer<ByteVar> {
    val bytes = value.encodeToByteArray()
    val pointer = nativeHeap.allocArray<ByteVar>(bytes.size + 1)
    bytes.forEachIndexed { index, byte -> pointer[index] = byte }
    pointer[bytes.size] = 0
    return pointer
}

/**
 * 把已打开的 database 能力下发 / 撤销。
 *
 * 必须在启动任何 native 插件之前调用；插件在 `worker_main` 里一次性读取。
 * [dialect] / [features] 来自被选中能力包的 `plugin.json`，会复制成稳定字符串，
 * 由 Host 持有到下一次撤销。
 */
internal fun setHostDatabase(
    api: COpaquePointer?,
    handle: COpaquePointer?,
    dialect: String? = null,
    features: List<String> = emptyList(),
) {
    databaseDialectValue?.let { nativeHeap.free(it) }
    databaseFeaturesArray?.let { nativeHeap.free(it) }
    databaseFeaturesValues.forEach { nativeHeap.free(it) }

    databaseDialectValue = dialect?.takeIf { it.isNotBlank() }?.let(::stableCString)
    databaseFeaturesValues = features.filter { it.isNotBlank() }.map(::stableCString)
    databaseFeaturesArray = if (databaseFeaturesValues.isEmpty()) {
        null
    } else {
        nativeHeap.allocArray<CPointerVar<ByteVar>>(databaseFeaturesValues.size).also { array ->
            databaseFeaturesValues.forEachIndexed { index, value -> array[index] = value }
        }
    }

    hostAbi.pointed.database = api
    hostAbi.pointed.database_handle = handle
    hostAbi.pointed.database_dialect = databaseDialectValue
    hostAbi.pointed.database_features = databaseFeaturesArray
    hostAbi.pointed.database_feature_count = databaseFeaturesValues.size.toUInt()
}

/**
 * 把已打开的脚本能力函数表下发 / 撤销。
 *
 * `script_lua` / `script_js` 都是 append-only 字段；插件在 `worker_main` 里读取一次。
 * 能力包关闭前必须先清空这里的指针。
 */
internal fun setHostScript(lua: COpaquePointer?, js: COpaquePointer? = null) {
    hostAbi.pointed.script_lua = lua
    hostAbi.pointed.script_js = js
}

/**
 * 回投事件的标量快照。
 *
 * 载荷在 [popHostEvent] 里就归还了，所以这里不保留指针，避免悬空读取。
 */
internal class HostEvent(
    val kind: Int,
    val source: ULong,
    val target: ULong,
    val correlation: ULong,
    val subject: ULong,
    val status: Int,
    val payload: ByteArray? = null,
)

/**
 * 把原始事件复制成标量快照。
 *
 * 载荷会被复制；返回后原事件可以立即 release。
 */
internal fun snapshotOf(event: CPointer<KeelEvent>): HostEvent {
    val e = event.pointed
    val payload = if (e.payload_size > 0u) {
        val size = e.payload_size.toInt()
        val source = e.payload
        if (source == null) {
            null
        } else {
            // 与插件侧 payloadOf 同理：memcpy 而不是逐字节的 readBytes
            ByteArray(size).also { bytes ->
                bytes.usePinned { keel_payload_copy(it.addressOf(0), source, size.toUInt()) }
            }
        }
    } else {
        null
    }
    return HostEvent(
        kind = e.kind.toInt(),
        source = e.source,
        target = e.target,
        correlation = e.correlation,
        subject = e.subject,
        status = e.status,
        payload = payload,
    )
}

/**
 * 从 Host 收件箱取一条事件，最多等 [timeoutMs] 毫秒。
 *
 * 载荷在返回前复制并归还，调用方拿到的是纯 Kotlin 快照。
 *
 * @return null 表示超时或队列已关闭
 */
internal fun popHostEvent(timeoutMs: UInt): HostEvent? = memScoped {
    val event = alloc<KeelEvent>()
    if (keel_queue_pop(hostInbox, event.ptr, timeoutMs) != KEEL_OK) return@memScoped null

    // 先复制标量与载荷；载荷按契约立即归还，之后指针不再有效
    val snapshot = snapshotOf(event.ptr)
    event.release?.invoke(event.release_user, event.ptr)
    snapshot
}

/**
 * 取一条原始事件交给 [handle] 处理，由它决定载荷归属。
 *
 * [handle] 返回 true 表示载荷所有权已转移（例如原样转发给目标插件 inbox）；
 * 返回 false 表示事件已被消费或丢弃，这里负责调用 release 归还载荷。
 *
 * @return false 表示收件箱为空或已关闭
 */
internal fun popHostEventRaw(timeoutMs: UInt, handle: (CPointer<KeelEvent>) -> Boolean): Boolean =
    memScoped {
        val event = alloc<KeelEvent>()
        if (keel_queue_pop(hostInbox, event.ptr, timeoutMs) != KEEL_OK) return@memScoped false
        if (!handle(event.ptr)) {
            event.release?.invoke(event.release_user, event.ptr)
        }
        true
    }
