package moe.lolosia.keel.host

import kotlin.concurrent.Volatile
import kotlinx.coroutines.channels.Channel
import moe.lolosia.keel.api.host.LogSubscribeReply

/**
 * JVM 侧的日志订阅表与合并唤醒。
 *
 * 与 Native 的 `LogHub` 语义一致：日志正文不进事件通道，写入方只置 [LogWake] 标记；
 * 后台线程每轮为每个订阅投**最多一条**无载荷 `LOG_WAKE`，插件收到后按游标拉取。
 * Host 本地订阅（控制台 / `HostLogSource.observe`）用协程通道代替跨运行时唤醒。
 */
internal object JvmLogHub {

    private class Sub(val id: Long, val pluginId: Long, val local: Channel<Unit>?)

    /** 每轮最多唤醒多少个订阅，避免日志风暴时只顾投唤醒。 */
    private const val WAKE_BUDGET = 8

    /** 轮询间隔：只做标记合并，不需要毫秒级精度。 */
    private const val POLL_MILLIS = 100L

    private val lock = Any()

    private var nextId = 1L

    private val subs = LinkedHashMap<Long, Sub>()

    @Volatile
    private var push: ((pluginId: Long, subscriptionId: Long) -> Boolean)? = null

    @Volatile
    private var running = false

    private var thread: Thread? = null

    /** 启动后台唤醒线程；[pushToPlugin] 返回 false 表示插件离线，订阅会被丢弃。 */
    fun start(pushToPlugin: (Long, Long) -> Boolean) {
        synchronized(lock) {
            push = pushToPlugin
            if (running) return
            running = true
            thread = Thread({ loop() }, "keel-log-wake").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun stop() {
        val current = synchronized(lock) {
            running = false
            thread.also { thread = null }
        }
        current?.interrupt()
    }

    fun subscribe(pluginId: Long, startId: Long): LogSubscribeReply = synchronized(lock) {
        // -1 表示「只要新日志」：游标停在当前最新 id 上
        val cursor = if (startId < 0) LogArchive.nextId() - 1 else startId
        val id = nextId++
        subs[id] = Sub(id, pluginId, null)
        LogSubscribeReply(id, cursor, LogArchive.firstId(), LogArchive.nextId())
    }

    fun unsubscribe(subscriptionId: Long) {
        synchronized(lock) { subs.remove(subscriptionId) }
    }

    /** 插件停用 / 卸载：丢掉它的全部订阅。 */
    fun dropPlugin(pluginId: Long) {
        synchronized(lock) { subs.entries.removeAll { it.value.pluginId == pluginId } }
    }

    /** Host 本地订阅（控制台 / 测试）：用协程通道代替跨运行时唤醒。 */
    fun registerLocal(channel: Channel<Unit>): Long = synchronized(lock) {
        val id = nextId++
        subs[id] = Sub(id, 0, channel)
        id
    }

    fun unregisterLocal(subscriptionId: Long) {
        synchronized(lock) { subs.remove(subscriptionId) }
    }

    /** 订阅是否归属于该插件；0 表示一次性拉取，不要求归属。 */
    fun owns(pluginId: Long, subscriptionId: Long): Boolean {
        if (subscriptionId == 0L) return true
        return synchronized(lock) { subs[subscriptionId]?.pluginId == pluginId }
    }

    private fun loop() {
        while (running) {
            try {
                Thread.sleep(POLL_MILLIS)
            } catch (_: InterruptedException) {
                return
            }
            flushWakes()
        }
    }

    /** 把合并的「有新日志」转成每个订阅一条唤醒。 */
    private fun flushWakes() {
        val sender = push ?: return
        if (!LogWake.consume()) return

        val batch = synchronized(lock) { subs.values.toList() }
        var sent = 0
        for (sub in batch) {
            if (sent >= WAKE_BUDGET) {
                // 这轮没轮到的订阅，下一轮继续
                LogWake.mark()
                break
            }
            val local = sub.local
            if (local != null) {
                local.trySend(Unit)
                sent++
                continue
            }
            if (sender(sub.pluginId, sub.id)) {
                sent++
            } else {
                synchronized(lock) { subs.remove(sub.id) }
            }
        }
    }
}
