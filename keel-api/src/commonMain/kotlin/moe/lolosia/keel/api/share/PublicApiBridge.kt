package moe.lolosia.keel.api.share

/**
 * `-api` 工件里镜像方法的调用入口。
 *
 * 镜像类与代理类只认识句柄与线名，真正的跨运行时投递由插件运行时安装进来。
 * 每个插件 dylib 各有一份状态，不会跨运行时共享。
 */
object PublicApiBridge {

    /** 插件运行时提供的真实投递实现。 */
    interface Remote {

        fun call(
            handle: Long,
            typeId: String,
            method: String,
            payload: ByteArray,
            owner: Boolean,
        ): ByteArray

        /**
         * [call] 的挂起版本：不阻塞调用线程，适合在协程里打开流。
         *
         * 默认实现退回阻塞版本；插件运行时覆盖为异步请求。
         */
        suspend fun callAsync(
            handle: Long,
            typeId: String,
            method: String,
            payload: ByteArray,
            owner: Boolean,
        ): ByteArray = call(handle, typeId, method, payload, owner)

        /** 拉取共享流的下一块。 */
        suspend fun pullStream(ref: SharedStreamRef, maxBytes: Int): SharedStreamChunk

        /** 关闭共享流；幂等，调用方取消时也要发。 */
        suspend fun closeStream(ref: SharedStreamRef)
    }

    private var remote: Remote? = null

    fun install(value: Remote) {
        remote = value
    }

    fun call(
        handle: Long,
        typeId: String,
        method: String,
        payload: ByteArray = ByteArray(0),
        owner: Boolean = false,
    ): ByteArray =
        (remote ?: error("PublicApi 运行时尚未安装")).call(handle, typeId, method, payload, owner)

    suspend fun callAsync(
        handle: Long,
        typeId: String,
        method: String,
        payload: ByteArray = ByteArray(0),
        owner: Boolean = false,
    ): ByteArray =
        (remote ?: error("PublicApi 运行时尚未安装"))
            .callAsync(handle, typeId, method, payload, owner)

    suspend fun pullStream(
        ref: SharedStreamRef,
        maxBytes: Int = DEFAULT_STREAM_CHUNK,
    ): SharedStreamChunk =
        (remote ?: error("PublicApi 运行时尚未安装")).pullStream(ref, maxBytes)

    suspend fun closeStream(ref: SharedStreamRef) {
        (remote ?: error("PublicApi 运行时尚未安装")).closeStream(ref)
    }
}

/** 单次拉取的默认上限；owner 侧还有 1 MiB 的硬上限。 */
private const val DEFAULT_STREAM_CHUNK: Int = 256 * 1024
