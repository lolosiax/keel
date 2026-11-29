package moe.lolosia.keel.api.worker

import kotlinx.cinterop.CPointer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import moe.lolosia.keel.abi.c.KeelLock
import moe.lolosia.keel.abi.c.keel_lock_create
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.*

/**
 * 插件侧的 `@PublicApi` 运行时。
 *
 * 维护三张表：
 * - [locals]：本插件自己持有的对象（句柄 → 实例 + 所有者侧分发器）；
 * - [handlers]：本插件声明的类型（typeId → 声明方侧分发器，内部按句柄持有影子）；
 * - [constructors]：本插件提供的构造器，供别的插件经 Host 请求实例。
 *
 * 入站调用先查 [locals]，未命中再交给 [handlers]；这样声明方既能服务自己的实例，
 * 也能服务别的插件声明的子类实例。只在 Worker 线程访问。
 */
internal object PublicApiObjects : PublicApiDirectory, PublicApiBridge.Remote {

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

    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建共享对象表锁失败")

    private val locals = mutableListOf<Local>()
    private val handlers = mutableMapOf<String, PublicApiDispatcher>()
    private val constructors = mutableMapOf<String, Constructor>()

    fun reset() {
        lock.withNativeLock {
            locals.clear()
            handlers.clear()
            constructors.clear()
        }
    }

    override fun declare(types: List<PublicApiType>, handlers: List<PublicApiDispatcher>) {
        lock.withNativeLock {
            this.handlers.putAll(handlers.associateBy { it.typeId })
        }
        if (types.isEmpty()) return
        callHost(
            HostSubjects.PUBLIC_API_DECLARE.toULong(),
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
        lock.withNativeLock {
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
            callHost(
                HostSubjects.PUBLIC_API_CREATE.toULong(),
                ServiceWire.encode(
                    SharedCreateRequest.serializer(),
                    SharedCreateRequest(key.typeId),
                ),
            ),
        )
        return factory(reply.handle)
    }

    /** Host 转来的构造命令：用注册的构造器建实例并接管句柄。 */
    fun create(command: SharedCreateCommand): SharedCreateReply {
        val constructor = lock.withNativeLock { constructors[command.typeId] }
            ?: throw IllegalStateException("没有为 ${command.typeId} 注册构造器")
        val instance = constructor.factory(command.handle)
        val dispatcher = constructor.dispatcher(instance)
        lock.withNativeLock {
            locals += Local(
                instance = instance,
                handle = command.handle,
                overrides = constructor.overrides,
                dispatcher = dispatcher,
            )
        }
        Log.info("created ${command.typeId} handle=${command.handle}", tag = "PublicApi")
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
        lock.withNativeLock { locals.firstOrNull { it.instance === instance } }?.let {
            return SharedRef(it.handle)
        }

        val reply = ServiceWire.decode(
            SharedHandleReply.serializer(),
            callHost(
                HostSubjects.PUBLIC_API_REGISTER.toULong(),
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
        lock.withNativeLock { locals += Local(instance, reply.handle, overrides, dispatcher) }
        return SharedRef(reply.handle)
    }

    override fun handleOf(instance: Any): Long =
        lock.withNativeLock { locals.firstOrNull { it.instance === instance } }?.handle
            ?: (instance as? SharedProxy)?.sharedHandle?.takeIf { it != 0L }
            // 本地对象第一次跨过插件边界时自动登记，业务代码不需要显式调用 shareHandle
            ?: (instance as? SharedExport)?.sharedRef(this)?.handle
            ?: throw IllegalArgumentException("对象尚未登记为 @PublicApi 共享对象")

    override fun release(instance: Any) {
        val local = lock.withNativeLock {
            val found = locals.firstOrNull { it.instance === instance } ?: return@withNativeLock null
            locals.remove(found)
            found
        } ?: return
        callHost(
            HostSubjects.PUBLIC_API_RELEASE.toULong(),
            ServiceWire.encode(SharedRef.serializer(), SharedRef(local.handle)),
        )
    }

    override fun <T : Any> getInstance(key: PublicApiKey<T>, factory: (Long) -> T): T? =
        runCatching { requireInstance(key, factory) }.getOrNull()

    override fun <T : Any> requireInstance(key: PublicApiKey<T>, factory: (Long) -> T): T {
        val reply = ServiceWire.decode(
            SharedHandleReply.serializer(),
            callHost(
                HostSubjects.PUBLIC_API_SINGLETON.toULong(),
                key.typeId.encodeToByteArray(),
            ),
        )
        return factory(reply.handle)
    }

    override fun call(
        handle: Long,
        typeId: String,
        method: String,
        payload: ByteArray,
        owner: Boolean,
    ): ByteArray {
        val call = newCall(parent = null)
        return callHost(
            HostSubjects.SHARED_CALL.toULong(),
            encodeCall(call, typeId, handle, method, payload, owner),
            CallLink.MAX_SILENCE,
            call,
        )
    }

    override suspend fun callAsync(
        handle: Long,
        typeId: String,
        method: String,
        payload: ByteArray,
        owner: Boolean,
    ): ByteArray {
        val call = newCall(parent = currentCoroutineContext()[CallContext])
        return callHostAsync(
            HostSubjects.SHARED_CALL.toULong(),
            encodeCall(call, typeId, handle, method, payload, owner),
            CallLink.MAX_SILENCE,
            call,
        )
    }

    private fun newCall(parent: CallContext?): CallContext {
        val callId = CallRegistry.nextCallId()
        val root = parent?.rootCallId?.takeIf { it.isNotEmpty() } ?: callId
        return CallContext(callId = callId, rootCallId = root, parentCallId = parent?.callId.orEmpty())
    }

    private fun encodeCall(
        call: CallContext,
        typeId: String,
        handle: Long,
        method: String,
        payload: ByteArray,
        owner: Boolean,
    ): ByteArray =
        ServiceWire.encode(
            SharedCall.serializer(),
            SharedCall(
                typeId = typeId,
                handle = handle,
                method = method,
                args = payload,
                owner = owner,
                callId = call.callId,
                rootCallId = call.rootCallId,
                parentCallId = call.parentCallId,
            ),
        )

    override suspend fun pullStream(ref: SharedStreamRef, maxBytes: Int): SharedStreamChunk {
        val bytes = callHostAsync(
            HostSubjects.SHARED_STREAM_PULL.toULong(),
            ServiceWire.encode(
                SharedStreamPullRequest.serializer(),
                SharedStreamPullRequest(ref.handle, ref.stream, maxBytes),
            ),
        )
        return SharedStreamWire.decode(bytes)
    }

    override suspend fun closeStream(ref: SharedStreamRef) {
        // 关闭是尽力而为：调用方取消 / 插件停用时 Host 可能已经不可达，
        // 这里不能把异常抛回 flow 的 finally；取消本身仍要向上传播。
        try {
            callHostAsync(
                HostSubjects.SHARED_STREAM_CLOSE.toULong(),
                ServiceWire.encode(SharedStreamRef.serializer(), ref),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // 忽略：流已经随 owner 一起消失
        }
    }

    /** 处理 Host 转来的共享对象调用；找不到对象或类型时抛异常，由 Worker 回错误包。 */
    suspend fun dispatch(call: SharedCall, callerModule: Long): ByteArray =
        withCallContext(call) {
            val local = lock.withNativeLock { locals.firstOrNull { it.handle == call.handle } }
            if (local != null) {
                return@withCallContext local.dispatcher.dispatch(
                    handle = call.handle,
                    method = call.method,
                    payload = call.args,
                    callerModule = callerModule,
                    overrides = local.overrides,
                )
            }
            val handler = lock.withNativeLock { handlers[call.typeId] }
                ?: throw IllegalStateException("未知的共享类型：${call.typeId}")
            handler.dispatch(
                handle = call.handle,
                method = call.method,
                payload = call.args,
                callerModule = callerModule,
                overrides = call.overrides.toSet(),
            )
        }

    /**
     * 让嵌套调用继承本跳的调用链。
     *
     * 分发器在 `dispatch` 内再次发起远端调用时，`callAsync` 会从上下文里读到
     * `rootCallId` / `parentCallId`，Host 才能沿调用树传播 RST。
     */
    private suspend fun <T> withCallContext(call: SharedCall, block: suspend () -> T): T {
        if (call.callId.isEmpty()) return block()
        val root = call.rootCallId.ifEmpty { call.callId }
        return withContext(CallContext(call.callId, root, call.parentCallId)) { block() }
    }
}
