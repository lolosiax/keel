package moe.lolosia.keel.api.worker

import kotlinx.coroutines.runBlocking
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.PublicApiBridge
import moe.lolosia.keel.api.share.PublicApiDeclareRequest
import moe.lolosia.keel.api.share.PublicApiDirectory
import moe.lolosia.keel.api.share.PublicApiDispatcher
import moe.lolosia.keel.api.share.PublicApiKey
import moe.lolosia.keel.api.share.PublicApiType
import moe.lolosia.keel.api.share.SharedCall
import moe.lolosia.keel.api.share.SharedCreateCommand
import moe.lolosia.keel.api.share.SharedCreateReply
import moe.lolosia.keel.api.share.SharedCreateRequest
import moe.lolosia.keel.api.share.SharedExport
import moe.lolosia.keel.api.share.SharedHandleReply
import moe.lolosia.keel.api.share.SharedProxy
import moe.lolosia.keel.api.share.SharedRef
import moe.lolosia.keel.api.share.SharedRegistration
import moe.lolosia.keel.api.share.SharedStreamChunk
import moe.lolosia.keel.api.share.SharedStreamPullRequest
import moe.lolosia.keel.api.share.SharedStreamRef
import moe.lolosia.keel.api.share.SharedStreamWire

/**
 * 插件侧 `@PublicApi` 运行时（JVM 调试版）。
 *
 * 与 Native 的 `PublicApiObjects` 同样的三张表：本地对象、声明方分发器、远程构造器。
 * 句柄由 Host 统一分配，保证跨插件唯一；本地句柄的调用直接在本运行时分发。
 */
internal object JvmPublicApi : PublicApiDirectory, PublicApiBridge.Remote {

    private class Local(
        val instance: Any,
        val handle: Long,
        val overrides: Set<String>,
        val dispatcher: PublicApiDispatcher,
    )

    private class Constructor(
        val factory: (Long) -> Any,
        val dispatcher: (Any) -> PublicApiDispatcher,
        val interfaces: List<String>,
        val overrides: Set<String>,
        val initialization: Boolean,
    )

    private val locals = mutableListOf<Local>()
    private val handlers = mutableMapOf<String, PublicApiDispatcher>()
    private val constructors = mutableMapOf<String, Constructor>()
    private val declaredTypes = mutableSetOf<String>()

    @Synchronized
    fun reset() {
        locals.clear()
        handlers.clear()
        constructors.clear()
        declaredTypes.clear()
    }

    override fun declare(types: List<PublicApiType>, handlers: List<PublicApiDispatcher>) {
        synchronized(this) {
            declaredTypes += types.map { it.typeId }
            this.handlers.putAll(handlers.associateBy { it.typeId })
        }
        if (types.isEmpty()) return
        JvmHostLink.request(
            HostSubjects.PUBLIC_API_DECLARE,
            ServiceWire.encode(
                PublicApiDeclareRequest.serializer(),
                PublicApiDeclareRequest(types),
            ),
        )
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> constructor(
        key: PublicApiKey<T>,
        factory: (Long) -> T,
        dispatcher: (T) -> PublicApiDispatcher,
        interfaces: List<String>,
        overrides: Set<String>,
        initialization: Boolean,
    ) {
        synchronized(this) {
            constructors[key.typeId] = Constructor(
                factory = factory,
                dispatcher = { dispatcher(it as T) },
                interfaces = interfaces,
                overrides = overrides,
                initialization = initialization,
            )
        }
    }

    override fun <T : Any> createInstance(key: PublicApiKey<T>, factory: (Long) -> T): T {
        val reply = ServiceWire.decode(
            SharedHandleReply.serializer(),
            JvmHostLink.request(
                HostSubjects.PUBLIC_API_CREATE,
                ServiceWire.encode(
                    SharedCreateRequest.serializer(),
                    SharedCreateRequest(key.typeId),
                ),
            ),
        )
        return factory(reply.handle)
    }

    /** Host 转来的构造命令。 */
    fun create(command: SharedCreateCommand): SharedCreateReply {
        val constructor = synchronized(this) { constructors[command.typeId] }
            ?: throw IllegalStateException("没有为 ${command.typeId} 注册构造器")
        val instance = constructor.factory(command.handle)
        val dispatcher = constructor.dispatcher(instance)
        synchronized(this) {
            locals += Local(instance, command.handle, constructor.overrides, dispatcher)
        }
        return SharedCreateReply(
            handle = command.handle,
            interfaces = constructor.interfaces,
            overrides = constructor.overrides.toList().sorted(),
            initialization = constructor.initialization,
        )
    }

    override fun <T : Any> register(
        instance: T,
        key: PublicApiKey<T>,
        dispatcher: PublicApiDispatcher,
        interfaces: List<String>,
        overrides: Set<String>,
        singleton: Boolean,
    ): SharedRef {
        synchronized(this) { locals.firstOrNull { it.instance === instance } }?.let {
            return SharedRef(it.handle)
        }

        val reply = ServiceWire.decode(
            SharedHandleReply.serializer(),
            JvmHostLink.request(
                HostSubjects.PUBLIC_API_REGISTER,
                ServiceWire.encode(
                    SharedRegistration.serializer(),
                    SharedRegistration(
                        typeId = key.typeId,
                        interfaces = interfaces,
                        overrides = overrides.toList().sorted(),
                        singleton = singleton,
                    ),
                ),
            ),
        )
        synchronized(this) { locals += Local(instance, reply.handle, overrides, dispatcher) }
        return SharedRef(reply.handle)
    }

    override fun handleOf(instance: Any): Long =
        synchronized(this) { locals.firstOrNull { it.instance === instance } }?.handle
            ?: (instance as? SharedProxy)?.sharedHandle?.takeIf { it != 0L }
            ?: (instance as? SharedExport)?.sharedRef(this)?.handle
            ?: throw IllegalArgumentException("对象尚未登记为 @PublicApi 共享对象")

    override fun release(instance: Any) {
        val local = synchronized(this) {
            val found = locals.firstOrNull { it.instance === instance } ?: return
            locals.remove(found)
            found
        }
        JvmHostLink.request(
            HostSubjects.PUBLIC_API_RELEASE,
            ServiceWire.encode(SharedRef.serializer(), SharedRef(local.handle)),
        )
    }

    override fun <T : Any> getInstance(key: PublicApiKey<T>, factory: (Long) -> T): T? =
        runCatching { requireInstance(key, factory) }.getOrNull()

    override fun <T : Any> requireInstance(key: PublicApiKey<T>, factory: (Long) -> T): T {
        val reply = ServiceWire.decode(
            SharedHandleReply.serializer(),
            JvmHostLink.request(
                HostSubjects.PUBLIC_API_SINGLETON,
                key.typeId.encodeToByteArray(),
            ),
        )
        return factory(reply.handle)
    }

    override fun call(handle: Long, typeId: String, method: String, payload: ByteArray, owner: Boolean): ByteArray {
        val call = SharedCall(typeId = typeId, handle = handle, method = method, args = payload, owner = owner)
        if (shouldHandleLocally(handle, typeId, method)) {
            return runBlocking { dispatch(call, JvmWorker.pluginId()) }
        }
        return JvmHostLink.request(
            HostSubjects.SHARED_CALL,
            ServiceWire.encode(SharedCall.serializer(), call),
        )
    }

    override suspend fun callAsync(
        handle: Long,
        typeId: String,
        method: String,
        payload: ByteArray,
        owner: Boolean,
    ): ByteArray {
        val call = SharedCall(
            typeId = typeId,
            handle = handle,
            method = method,
            args = payload,
            owner = owner,
        )
        if (shouldHandleLocally(handle, typeId, method)) {
            return dispatch(call, JvmWorker.pluginId())
        }
        return JvmHostLink.requestAsync(
            HostSubjects.SHARED_CALL,
            ServiceWire.encode(SharedCall.serializer(), call),
        )
    }

    override suspend fun pullStream(ref: SharedStreamRef, maxBytes: Int): SharedStreamChunk {
        val bytes = JvmHostLink.requestAsync(
            HostSubjects.SHARED_STREAM_PULL,
            ServiceWire.encode(
                SharedStreamPullRequest.serializer(),
                SharedStreamPullRequest(ref.handle, ref.stream, maxBytes),
            ),
        )
        return SharedStreamWire.decode(bytes)
    }

    override suspend fun closeStream(ref: SharedStreamRef) {
        runCatching {
            JvmHostLink.requestAsync(
                HostSubjects.SHARED_STREAM_CLOSE,
                ServiceWire.encode(SharedStreamRef.serializer(), ref),
            )
        }
    }

    /**
     * 只有「句柄是本插件的本地实例」且「类型也是本插件声明的」时才就地分发。
     *
     * `base.xxx` 必须交给声明方的影子执行，不能走本地捷径；否则子类插件会
     * 用所有者分发器执行基类方法。
     */
    private fun shouldHandleLocally(handle: Long, typeId: String, method: String): Boolean {
        if (method.startsWith("base.")) return false
        return synchronized(this) {
            locals.any { it.handle == handle } && declaredTypes.contains(typeId)
        }
    }

    /** 处理 Host 转来的共享对象调用。 */
    suspend fun dispatch(call: SharedCall, callerModule: Long): ByteArray {
        val local = synchronized(this) { locals.firstOrNull { it.handle == call.handle } }
        if (local != null) {
            return local.dispatcher.dispatch(
                handle = call.handle,
                method = call.method,
                payload = call.args,
                callerModule = callerModule,
                overrides = local.overrides,
            )
        }
        val handler = synchronized(this) {
            handlers[call.typeId] ?: throw IllegalStateException(
                "未知的共享类型：${call.typeId}" +
                    "（plugin=${JvmWorker.pluginId()}, handle=${call.handle}, " +
                    "locals=${locals.map { it.handle }}, declared=$declaredTypes）",
            )
        }
        return handler.dispatch(
            handle = call.handle,
            method = call.method,
            payload = call.args,
            callerModule = callerModule,
            overrides = call.overrides.toSet(),
        )
    }

    /** Host 转来的构造命令（供事件分发使用）。 */
    fun createFromHost(command: SharedCreateCommand): SharedCreateReply = create(command)
}
