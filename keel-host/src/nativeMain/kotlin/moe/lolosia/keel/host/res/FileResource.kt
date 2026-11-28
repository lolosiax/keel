package moe.lolosia.keel.host.res

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import moe.lolosia.keel.api.res.Resource
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread

/** 分块读盘的资源实现；`seekable = true`，支持 Range。 */
internal class FileResource(
    override val name: String,
    private val path: String,
    override val size: Long,
    override val lastModified: Long?,
) : Resource {

    override val contentType: String? = null

    override val etag: String? = null

    override val seekable: Boolean get() = true

    override fun open(offset: Long, length: Long?): Flow<ByteArray> = flow {
        val start = offset.coerceIn(0L, size)
        val end = if (length == null) size else minOf(size, start + length)
        if (start >= end) return@flow

        val file = fopen(path, "rb") ?: error("无法打开资源：$path")
        try {
            if (!seekFile(file, start)) error("无法定位资源：$path")
            var remaining = end - start
            val buffer = ByteArray(FILE_CHUNK)
            while (remaining > 0) {
                val wanted = minOf(remaining, buffer.size.toLong()).toInt()
                val read = buffer.usePinned {
                    fread(it.addressOf(0), 1uL, wanted.toULong(), file).toInt()
                }
                if (read <= 0) break
                emit(buffer.copyOf(read))
                remaining -= read
            }
        } finally {
            fclose(file)
        }
    }.flowOn(Dispatchers.IO)
}
