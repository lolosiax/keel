package moe.lolosia.keel.api.worker

import kotlinx.cinterop.CPointer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import moe.lolosia.keel.abi.c.KeelLock
import moe.lolosia.keel.abi.c.keel_lock_create
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.res.ResourcePullReply

/**
 * 插件侧资源读取会话表。
 *
 * 与 [HttpStreams] 同构：首次 pull 时 resolve 出 [moe.lolosia.keel.api.res.Resource]，
 * 在插件 scope 上收集它的 Flow，Host 逐块拉取；客户端断开时 Host 发 CLOSE 取消。
 *
 * - 每个会话一个容量为 1 的 channel，Host 不拉取时形成反压；
 * - 表可能从多个线程访问（pull 在 compute、close 在事件泵），用 C 互斥量保护。
 */
internal object ResourceStreams {

    private class Session(val job: Job, val channel: Channel<ByteArray>)

    /** 一次 pull 的最长等待；超时回 `pending`，Host 会继续拉。 */
    private val PULL_WAIT = 20.seconds

    /** 单次回包的硬上限，避免把整块大文件塞进一个事件。 */
    private const val MAX_CHUNK = 1024 * 1024

    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建资源流互斥量失败")

    private val sessions = mutableMapOf<String, Session>()

    private var nextId: Long = 0

    /** 打开一个资源 Flow 并立即尝试取第一块。 */
    suspend fun open(flow: Flow<ByteArray>): ResourcePullReply {
        val scope = PluginWorker.pluginContext?.scope
            ?: return ResourcePullReply(found = false, eof = true)
        val id = lock.withNativeLock { "rs${++nextId}" }
        val channel = Channel<ByteArray>(capacity = 1)
        val job = scope.launch {
            try {
                flow.collect { chunk ->
                    if (chunk.isEmpty()) return@collect
                    var offset = 0
                    while (offset < chunk.size) {
                        val end = minOf(chunk.size, offset + MAX_CHUNK)
                        channel.send(chunk.copyOfRange(offset, end))
                        offset = end
                    }
                }
                channel.close()
            } catch (e: CancellationException) {
                channel.cancel(e)
                throw e
            } catch (t: Throwable) {
                Log.warn("资源流提前结束：${t.message}", tag = "Res")
                channel.close(t)
            }
        }
        lock.withNativeLock { sessions[id] = Session(job, channel) }
        return pull(id)
    }

    /** 拉取下一块；会话不存在时直接 EOF，空闲时返回 `pending`。 */
    suspend fun pull(id: String): ResourcePullReply {
        val session = lock.withNativeLock { sessions[id] }
            ?: return ResourcePullReply(sessionId = id, eof = true)
        val result = withTimeoutOrNull(PULL_WAIT) { session.channel.receiveCatching() }
            ?: return ResourcePullReply(sessionId = id, pending = true)

        val chunk = result.getOrNull()
        if (chunk == null) {
            lock.withNativeLock { sessions.remove(id) }
            session.job.cancel()
            val cause = result.exceptionOrNull()
            if (cause != null && cause !is CancellationException) throw cause
            return ResourcePullReply(sessionId = id, eof = true)
        }
        return ResourcePullReply(sessionId = id, bytes = chunk)
    }

    /** 客户端断开 / 写出结束：取消收集协程并释放 Flow。 */
    fun close(id: String) {
        val session = lock.withNativeLock { sessions.remove(id) } ?: return
        session.job.cancel()
        session.channel.cancel()
    }

    /** 停用插件：取消全部会话。 */
    fun reset() {
        val snapshot = lock.withNativeLock {
            sessions.values.toList().also { sessions.clear() }
        }
        snapshot.forEach {
            it.job.cancel()
            it.channel.cancel()
        }
    }
}
