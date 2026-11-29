package moe.lolosia.keel.host.sse

import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.host.currentTimeMillis

/**
 * Host 侧的 SSE 连接注册表。
 *
 * 与 backend 的 `SseService` 同语义：`POST /api/sse` 换标识 → `GET /api/sse?eventSourceId=`
 * 建流 → `POST /api/sse/registry` 把连接绑到登录用户（浏览器原生 `EventSource`
 * 不能带自定义头，建流请求永远是匿名的）。
 *
 * 连接表只在 Host 运行时里，插件不直接持有连接；后续要推送日志 / 指标时，
 * 由 Host 在对应位置调用 [broadcast]，插件侧仍走事件泵。
 */
internal object HostSse {

    private class Entry(val source: HostSseSource, var userId: String? = null)

    private val lock = Mutex()
    private val entries = mutableMapOf<String, Entry>()

    /** 连接数的无锁快照；日志 / 指标广播前用它做廉价判断。 */
    @Volatile
    private var activeCount: Int = 0

    /** 异步广播用的后台调度器；广播与 HTTP 请求互不阻塞。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 同一进程内的自增序号，配合时间戳即可保证标识唯一（不需要加密随机数）。 */
    private var sequence: Long = 0

    /** 分配一个新的连接标识。 */
    suspend fun createId(): String = lock.withLock {
        sequence += 1
        "sse-${currentTimeMillis()}-$sequence"
    }

    /** 建立连接并登记；关闭由 [HostSseContent] 在写循环结束时回调 [closed]。 */
    suspend fun open(id: String): HostSseSource = lock.withLock {
        val source = HostSseSource(id)
        entries[id] = Entry(source)
        activeCount = entries.size
        Log.info("SSE 连接已建立：$id", tag = "SSE")
        source.send("status", "\"connect successful\"")
        source
    }

    /** 把已建立的连接绑到用户；标识对不上（连接已断开）时静默忽略。 */
    suspend fun bind(id: String, userId: String) {
        val bound = lock.withLock {
            val entry = entries[id] ?: return@withLock false
            entry.userId = userId
            true
        }
        if (bound) Log.info("SSE 连接已绑定：$id → $userId", tag = "SSE")
    }

    /** 写循环结束（客户端断开或 Host 停机）后注销。 */
    suspend fun closed(id: String) {
        var removed = false
        lock.withLock {
            removed = entries.remove(id) != null
            activeCount = entries.size
        }
        if (removed) Log.info("SSE 连接已关闭：$id", tag = "SSE")
    }

    /**
     * 向已绑定用户的连接广播一个事件。
     *
     * 未绑定用户的连接（登录页那种匿名连接）一律不推；[toUserId] 非空时只推给该用户，
     * 同一用户只判定一次权限，[allow] 抛异常按「不放行」处理。
     * 队列满或连接已关闭时静默丢帧，不反压调用方。
     */
    suspend fun broadcast(
        event: String,
        data: String? = null,
        toUserId: String? = null,
        allow: suspend (String) -> Boolean = { true },
    ) {
        val targets = lock.withLock {
            entries.values.mapNotNull { entry ->
                val userId = entry.userId ?: return@mapNotNull null
                if (toUserId != null && userId != toUserId) return@mapNotNull null
                userId to entry.source
            }
        }
        val decided = mutableMapOf<String, Boolean>()
        for ((userId, source) in targets) {
            val allowed = decided.getOrPut(userId) { runCatching { allow(userId) }.getOrDefault(false) }
            if (allowed) source.send(event, data)
        }
    }

    /**
     * 异步广播；供事件泵线程调用。
     *
     * 权限判定可能反向请求授权插件（`HostPump.request`），不能占用泵线程同步等待，
     * 所以这里换到后台调度器执行，失败只记日志（at-most-once）。
     */
    fun broadcastAsync(
        event: String,
        data: String?,
        toUserId: String?,
        allow: suspend (String) -> Boolean = { true },
    ) {
        scope.launch {
            runCatching { broadcast(event, data, toUserId, allow) }
                .onFailure { Log.warn("SSE 广播失败：${it.message}", tag = "SSE") }
        }
    }

    /** 关闭全部连接（Host 停机时调用，让写循环尽快结束）。 */
    suspend fun closeAll() {
        val sources = lock.withLock {
            entries.values.map { it.source }.also {
                entries.clear()
                activeCount = 0
            }
        }
        sources.forEach { it.close() }
        if (sources.isNotEmpty()) Log.info("SSE 连接随 Host 关闭：${sources.size} 条", tag = "SSE")
    }

    suspend fun connectionCount(): Int = lock.withLock { entries.size }

    /** 无锁读取当前连接数；日志与指标广播用。 */
    fun connectionCountNow(): Int = activeCount

    fun hasConnections(): Boolean = activeCount > 0
}
