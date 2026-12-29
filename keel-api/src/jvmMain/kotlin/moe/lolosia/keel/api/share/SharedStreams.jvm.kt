package moe.lolosia.keel.api.share

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.worker.JvmWorker

/**
 * 插件侧共享流会话表（JVM 调试版）。
 *
 * 语义与 Native 版一致：每个会话一个容量 1 的 channel 形成背压，Host 按
 * `(handle, stream)` 逐块拉取；插件停用时取消全部收集协程。
 */
object SharedStreams {

    private class Session(
        val job: Job,
        val channel: Channel<ByteArray>,
        var remainder: ByteArray? = null,
    )

    private data class Key(val handle: Long, val stream: Long)

    private const val PULL_WAIT_MS = 2_000L
    private const val MAX_CHUNK = 1024 * 1024
    private const val BATCH_ITEMS = 32

    private val sessions = ConcurrentHashMap<Key, Session>()
    private var nextId: Long = 0
    private val lock = Any()

    fun openRaw(handle: Long, flow: Flow<ByteArray>): SharedStreamRef {
        val channel = Channel<ByteArray>(capacity = 1)
        val stream = nextStream()
        val job = JvmWorker.scope.launch {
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
        sessions[Key(handle, stream)] = Session(job, channel)
        return SharedStreamRef(handle, stream)
    }

    fun <T> open(handle: Long, flow: Flow<T>, serializer: KSerializer<T>): SharedStreamRef {
        val channel = Channel<ByteArray>(capacity = 1)
        val stream = nextStream()
        val batchSerializer = ListSerializer(serializer)
        val job = JvmWorker.scope.launch {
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
        sessions[Key(handle, stream)] = Session(job, channel)
        return SharedStreamRef(handle, stream)
    }

    suspend fun pull(ref: SharedStreamRef, maxBytes: Int): SharedStreamChunk {
        val key = Key(ref.handle, ref.stream)
        val session = sessions[key] ?: return SharedStreamChunk(eof = true)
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

        val result = withTimeoutOrNull(PULL_WAIT_MS) { session.channel.receiveCatching() }
            ?: return SharedStreamChunk(pending = true)
        val chunk = result.getOrNull()
        if (chunk == null) {
            sessions.remove(key)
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

    fun close(ref: SharedStreamRef) {
        val session = sessions.remove(Key(ref.handle, ref.stream)) ?: return
        session.job.cancel()
        session.channel.cancel()
    }

    fun reset() {
        val snapshot = sessions.values.toList()
        sessions.clear()
        snapshot.forEach {
            it.job.cancel()
            it.channel.cancel()
        }
    }

    private fun nextStream(): Long = synchronized(lock) { ++nextId }
}
