package moe.lolosia.keel.plugins.image

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.builtins.serializer
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.PublicApiDirectory
import moe.lolosia.keel.api.share.PublicApiDispatcher
import moe.lolosia.keel.api.share.PublicApiKey
import moe.lolosia.keel.api.share.SharedExport
import moe.lolosia.keel.api.share.SharedRef
import moe.lolosia.keel.api.share.SharedStreamRef
import moe.lolosia.keel.api.share.SharedStreams
import moe.lolosia.keel.plugins.image.api.dto.ImageReadRequest
import moe.lolosia.keel.plugins.image.api.service.ImageSource

/**
 * 以内存字节为后端的 [ImageSource]。
 *
 * 只作为参数传给第三方 codec；第一次跨界时由 `handleOf` 自动登记，
 * 之后的 `open` 由 [ByteSourceDispatcher] 在本插件 Worker 上建立共享流会话。
 */
internal class ByteSource(private val bytes: ByteArray) : ImageSource, SharedExport {

    private var handle: Long = 0L

    override suspend fun size(): Long = bytes.size.toLong()

    override suspend fun open(request: ImageReadRequest): Flow<ByteArray> = flow {
        val start = request.offset
        val end = if (request.length < 0) bytes.size.toLong() else start + request.length
        require(start in 0..bytes.size.toLong()) { "offset out of range: $start" }
        require(end in start..bytes.size.toLong()) { "length out of range: ${request.length}" }
        var offset = start.toInt()
        val stop = end.toInt()
        while (offset < stop) {
            val next = minOf(offset + CHUNK, stop)
            emit(bytes.copyOfRange(offset, next))
            offset = next
        }
    }

    override fun sharedRef(directory: PublicApiDirectory): SharedRef {
        if (handle != 0L) return SharedRef(handle)
        val ref = directory.register(
            instance = this,
            key = PublicApiKey<ImageSource>(IMAGE_SOURCE_TYPE_ID),
            dispatcher = ByteSourceDispatcher(this),
            singleton = false,
        )
        handle = ref.handle
        return ref
    }

    private companion object {
        const val CHUNK = 64 * 1024
    }
}

/** `@PublicApi` 未显式指定 id，typeId 就是 FQN；impl 模块没有生成的 Key 文件。 */
internal const val IMAGE_SOURCE_TYPE_ID = "moe.lolosia.keel.plugins.image.api.service.ImageSource"

/** 手写分发器：`ImageSource` 是每实例共享对象，KSP 只生成单例 / provider 的分发器。 */
internal class ByteSourceDispatcher(private val impl: ByteSource) : PublicApiDispatcher {

    override val typeId: String = IMAGE_SOURCE_TYPE_ID

    override suspend fun dispatch(
        handle: Long,
        method: String,
        payload: ByteArray,
        callerModule: Long,
        overrides: Set<String>,
    ): ByteArray = when (method) {
        "size" -> ServiceWire.encode(Long.serializer(), impl.size())
        "open" -> {
            val request = ServiceWire.decode(ImageReadRequest.serializer(), payload)
            val ref = SharedStreams.openRaw(handle, impl.open(request))
            ServiceWire.encode(SharedStreamRef.serializer(), ref)
        }

        else -> throw IllegalArgumentException("ImageSource has no method $method")
    }
}
