package moe.lolosia.keel.api.res

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * 内存资源的便捷实现：元数据稳定、可重放，适合模板、动态生成的小文件。
 *
 * 大文件请实现 [Resource] 自己流式读取，不要整包放进内存。
 */
class ByteArrayResource(
    override val name: String,
    private val bytes: ByteArray,
    override val contentType: String? = null,
    override val lastModified: Long? = null,
    override val etag: String? = null,
) : Resource {

    override val size: Long get() = bytes.size.toLong()

    override val seekable: Boolean get() = true

    override fun open(offset: Long, length: Long?): Flow<ByteArray> = flow {
        val start = offset.coerceIn(0L, bytes.size.toLong()).toInt()
        val end = if (length == null) {
            bytes.size
        } else {
            minOf(bytes.size.toLong(), start + length).toInt()
        }
        var cursor = start
        while (cursor < end) {
            val next = minOf(end, cursor + CHUNK_BYTES)
            emit(bytes.copyOfRange(cursor, next))
            cursor = next
        }
    }

    private companion object {
        const val CHUNK_BYTES = 64 * 1024
    }
}
