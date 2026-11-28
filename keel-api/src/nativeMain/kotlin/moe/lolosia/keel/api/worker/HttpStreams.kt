package moe.lolosia.keel.api.worker

import kotlinx.cinterop.CPointer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import moe.lolosia.keel.abi.c.*
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.web.HttpStreamChunk

/**
 * 插件侧流式响应登记表。
 *
 * 控制器返回 `ResponseBody.Stream` 时由 [PluginRoutes.toWire] 登记，Host 随后用
 * `KEEL_SUBJECT_HTTP_STREAM_PULL` 逐块拉取，直到 EOF 或客户端断开。
 *
 * - 每个流一个容量为 1 的 channel：Host 不拉取时收集协程会挂起，形成反压；
 * - 表可能从多个插件线程访问（HTTP 处理在 compute 线程，关闭在事件泵线程），
 *   用 C 侧互斥量保护，不在锁内做任何挂起操作。
 */
internal object HttpStreams {

    private class Session(val job: Job, val channel: Channel<ByteArray>)

    /** 一次 pull 的最长等待；超时返回 `pending`，Host 会继续拉取。 */
    private val PULL_WAIT = 20.seconds

    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建响应流互斥量失败")

    private val sessions = mutableMapOf<String, Session>()

    private var nextId: Long = 0

    /** 登记一个响应流并启动收集协程，返回 streamId。 */
    fun open(flow: Flow<ByteArray>): String {
        val scope = PluginWorker.pluginContext?.scope
            ?: throw IllegalStateException("插件上下文尚未就绪，无法输出流式响应")
        val id = lock.withNativeLock { "s${++nextId}" }
        val channel = Channel<ByteArray>(capacity = 1)
        val job = scope.launch {
            try {
                flow.collect { chunk -> if (chunk.isNotEmpty()) channel.send(chunk) }
                channel.close()
            } catch (e: CancellationException) {
                channel.cancel(e)
                throw e
            } catch (t: Throwable) {
                Log.warn("响应流提前结束：${t.message}", tag = "Http")
                channel.close(t)
            }
        }
        lock.withNativeLock { sessions[id] = Session(job, channel) }
        return id
    }

    /** 拉取下一块；流不存在时直接 EOF，空闲时返回 `pending`。 */
    suspend fun pull(id: String): HttpStreamChunk {
        val session = lock.withNativeLock { sessions[id] } ?: return HttpStreamChunk(eof = true)
        val result = withTimeoutOrNull(PULL_WAIT) { session.channel.receiveCatching() }
            ?: return HttpStreamChunk(pending = true)
        val chunk = result.getOrNull()
        if (chunk == null) {
            lock.withNativeLock { sessions.remove(id) }
            session.job.cancel()
            val cause = result.exceptionOrNull()
            if (cause != null && cause !is CancellationException) throw cause
            return HttpStreamChunk(eof = true)
        }
        return HttpStreamChunk(bytes = chunk)
    }

    /** 客户端断开 / 写出结束：取消收集协程并释放 Flow。 */
    fun close(id: String) {
        val session = lock.withNativeLock { sessions.remove(id) } ?: return
        session.job.cancel()
        session.channel.cancel()
    }
}
