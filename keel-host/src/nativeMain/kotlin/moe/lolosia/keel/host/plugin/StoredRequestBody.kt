package moe.lolosia.keel.host.plugin

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import moe.lolosia.keel.api.host.HttpBodyReply
import platform.posix.FILE
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.remove

/**
 * 一次 HTTP 请求体在 Host 侧的存放方式。
 *
 * - 小请求体留在 [memory]，随 `HttpRouteRequest` 一次性交给插件；
 * - 大请求体落在缓存目录，[id] 非空，插件通过 `HostSubjects.HTTP_BODY` 分块拉取。
 */
internal class StoredRequestBody(
    val id: String?,
    private val memory: ByteArray?,
    private val path: String?,
    val length: Long,
) {

    private var owner: ULong? = null
    private var offset: Long = 0
    private var file: CPointer<FILE>? = null

    /** 是否走分块读取。 */
    val streaming: Boolean get() = id != null

    fun memoryBytes(): ByteArray = memory ?: ByteArray(0)

    /**
     * 读取下一块；只有分块请求体需要调用。
     *
     * 首次读取会绑定 [pluginId]，之后不允许其它插件读取同一请求体。
     */
    @OptIn(ExperimentalForeignApi::class)
    fun read(pluginId: ULong, maxBytes: Int): HttpBodyReply {
        val streamId = id ?: return HttpBodyReply(eof = true)
        val current = owner
        if (current == null) {
            owner = pluginId
        } else {
            require(current == pluginId) {
                "请求体 $streamId 属于插件 $current，不能被 $pluginId 读取"
            }
        }
        if (offset >= length) return HttpBodyReply(eof = true)

        val inMemory = memory
        if (inMemory != null) {
            val end = minOf(inMemory.size.toLong(), offset + maxBytes).toInt()
            val bytes = inMemory.copyOfRange(offset.toInt(), end)
            offset = end.toLong()
            return HttpBodyReply(bytes, eof = offset >= length)
        }

        val handle = file ?: run {
            val opened = fopen(path!!, "rb") ?: throw IllegalStateException("无法读取请求体缓存：$path")
            file = opened
            opened
        }
        val wanted = minOf(maxBytes.toLong(), length - offset).toInt()
        val buffer = ByteArray(wanted)
        val read = buffer.usePinned {
            fread(it.addressOf(0), 1uL, buffer.size.toULong(), handle).toInt()
        }
        if (read <= 0) return HttpBodyReply(eof = true)
        offset += read
        return HttpBodyReply(buffer.copyOf(read), eof = offset >= length)
    }

    /** 关闭文件句柄并删除落盘缓存；内存请求体是空操作。 */
    fun close() {
        file?.let { fclose(it) }
        file = null
        path?.let { remove(it) }
    }
}
