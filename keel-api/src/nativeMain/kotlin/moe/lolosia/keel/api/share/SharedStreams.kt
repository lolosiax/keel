package moe.lolosia.keel.api.share

import kotlin.time.Duration.Companion.seconds
import kotlinx.cinterop.CPointer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import moe.lolosia.keel.abi.c.KeelLock
import moe.lolosia.keel.abi.c.keel_lock_create
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.worker.PluginWorker
import moe.lolosia.keel.api.worker.withNativeLock

/**
 * 插件侧共享流会话表。
 *
 * 由生成的分发器在方法返回 `Flow<T>` 时调用 [open] / [openRaw] 建立会话，
 * 调用方经 Host 用 `SHARED_STREAM_PULL` 逐块拉取；会话以 `(对象句柄, 会话号)` 标识。
 *
 * - 每个会话一个容量为 1 的 channel：Host 不拉取时收集协程挂起，形成背压；
 * - 表可能从多个线程访问（拉取在 compute、关闭在事件泵），用 C 互斥量保护，
 *   不在锁内做任何挂起操作；
 * - 插件停用时 [reset] 取消全部收集协程。
 */
object SharedStreams {

    private class Session(
        val job: Job,
        val channel: Channel<ByteArray>,
        var remainder: ByteArray? = null,
    )

    private data class Key(val handle: Long, val stream: Long)

    /** 一次拉取的最长等待；超过就回 `pending`，让 Host 立即回包。 */
    private val PULL_WAIT = 2.seconds

    /** 单块硬上限，避免把超大块塞进一个事件。 */
    private const val MAX_CHUNK = 1024 * 1024

    /** 泛型流一批最多攒多少个元素。 */
    private const val BATCH_ITEMS = 32

    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建共享流互斥量失败")

    private val sessions = mutableMapOf<Key, Session>()

    private var nextId: Long = 0

    /** 原始字节流：每块按 [MAX_CHUNK] 切分后入会话，不经过 CBOR。 */
    fun openRaw(handle: Long, flow: Flow<ByteArray>): SharedStreamRef {
        val channel = Channel<ByteArray>(capacity = 1)
        val stream = nextStream()
        val job = scope().launch {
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
                Log.warn("共享字节流提前结束：${t.message}", tag = "Shared")
                channel.close(t)
            }
        }
        register(Key(handle, stream), Session(job, channel))
        return SharedStreamRef(handle, stream)
    }

    /** 泛型流：攒成 `List<T>` 后按批编码，调用方按元素逐个 emit。 */
    fun <T> open(handle: Long, flow: Flow<T>, serializer: KSerializer<T>): SharedStreamRef {
        val channel = Channel<ByteArray>(capacity = 1)
        val stream = nextStream()
        val batchSerializer = ListSerializer(serializer)
        val job = scope().launch {
            try {
                val batch = ArrayList<T>(BATCH_ITEMS)
                flow.collect { item ->
                    batch += item
                    if (batch.size >= BATCH_ITEMS) {
                        channel.send(ServiceWire.encode(batchSerializer, batch.toList()))
                        batch.clear()
                    }
                }
                if (batch.isNotEmpty()) {
                    channel.send(ServiceWire.encode(batchSerializer, batch.toList()))
                }
                channel.close()
            } catch (e: CancellationException) {
                channel.cancel(e)
                throw e
            } catch (t: Throwable) {
                Log.warn("共享对象流提前结束：${t.message}", tag = "Shared")
                channel.close(t)
            }
        }
        register(Key(handle, stream), Session(job, channel))
        return SharedStreamRef(handle, stream)
    }

    /** 拉取下一块；会话不存在时直接 EOF，空闲时返回 `pending`。 */
    suspend fun pull(ref: SharedStreamRef, maxBytes: Int): SharedStreamChunk {
        val key = Key(ref.handle, ref.stream)
        val session = lock.withNativeLock { sessions[key] }
            ?: return SharedStreamChunk(eof = true)
        val limit = if (maxBytes > 0) minOf(maxBytes, MAX_CHUNK) else MAX_CHUNK

        session.remainder?.let { remainder ->
            val take = minOf(remainder.size, limit)
            session.remainder = if (take < remainder.size) {
                remainder.copyOfRange(take, remainder.size)
            } else {
                null
            }
            return SharedStreamChunk(bytes = remainder.copyOf(take))
        }

        val result = withTimeoutOrNull(PULL_WAIT) { session.channel.receiveCatching() }
            ?: return SharedStreamChunk(pending = true)
        val chunk = result.getOrNull()
        if (chunk == null) {
            lock.withNativeLock { sessions.remove(key) }
            session.job.cancel()
            val cause = result.exceptionOrNull()
            if (cause != null && cause !is CancellationException) throw cause
            return SharedStreamChunk(eof = true)
        }
        if (chunk.size > limit) {
            session.remainder = chunk.copyOfRange(limit, chunk.size)
            return SharedStreamChunk(bytes = chunk.copyOf(limit))
        }
        return SharedStreamChunk(bytes = chunk)
    }

    /** 关闭一条流；幂等。 */
    fun close(ref: SharedStreamRef) {
        val session = lock.withNativeLock { sessions.remove(Key(ref.handle, ref.stream)) }
            ?: return
        session.job.cancel()
        session.channel.cancel()
    }

    /** 插件停用：取消全部会话。 */
    fun reset() {
        val snapshot = lock.withNativeLock {
            sessions.values.toList().also { sessions.clear() }
        }
        snapshot.forEach {
            it.job.cancel()
            it.channel.cancel()
        }
    }

    private fun nextStream(): Long = lock.withNativeLock { ++nextId }

    private fun register(key: Key, session: Session) {
        lock.withNativeLock { sessions[key] = session }
    }

    private fun scope() = PluginWorker.pluginContext?.scope
        ?: throw IllegalStateException("插件上下文尚未就绪，无法打开共享流")
}
