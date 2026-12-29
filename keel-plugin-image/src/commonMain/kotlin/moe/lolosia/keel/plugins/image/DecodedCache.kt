package moe.lolosia.keel.plugins.image

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.lolosia.keel.image.ImageData

/**
 * 解码结果的字节限额 LRU。
 *
 * 只缓存全尺寸解码结果；缩略图另有磁盘缓存，不占这里的内存。
 */
internal class DecodedCache(private val maxBytes: Long) {

    private val mutex = Mutex()
    private val entries = LinkedHashMap<String, ImageData>()
    private var bytes = 0L

    suspend fun get(hash: String): ImageData? = mutex.withLock {
        val value = entries.remove(hash) ?: return@withLock null
        entries[hash] = value
        value
    }

    suspend fun put(hash: String, data: ImageData) = mutex.withLock {
        entries.remove(hash)?.let { bytes -= it.pixels.size }
        entries[hash] = data
        bytes += data.pixels.size
        while (bytes > maxBytes && entries.isNotEmpty()) {
            val oldest = entries.keys.first()
            val removed = entries.remove(oldest) ?: break
            bytes -= removed.pixels.size
        }
    }

    suspend fun remove(hash: String) = mutex.withLock {
        entries.remove(hash)?.let { bytes -= it.pixels.size }
    }

    suspend fun stats(): Pair<Int, Long> = mutex.withLock { entries.size to bytes }
}
