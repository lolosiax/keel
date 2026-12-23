package moe.lolosia.keel.api.worker

import kotlinx.cinterop.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import moe.lolosia.keel.abi.c.*
import moe.lolosia.keel.api.*
import moe.lolosia.keel.api.auth.*
import moe.lolosia.keel.api.debug.Debug
import moe.lolosia.keel.api.error.*
import moe.lolosia.keel.api.host.*
import moe.lolosia.keel.api.messaging.*
import moe.lolosia.keel.api.res.*
import moe.lolosia.keel.api.service.*
import moe.lolosia.keel.api.share.*
import moe.lolosia.keel.api.web.*

/**
 * 插件 Worker 的通用运行时。
 *
 * KSP 生成的 `keel_plugin_worker_main` 只负责把插件类交给这里；实例的创建、事件分发与
 * 销毁都在本对象内完成。每个插件 dylib 只有一份状态，且只在事件泵线程上访问。
 */
object PluginWorker {

    /** 当前插件实例；只在 Worker 线程读写。 */
    internal var plugin: Plugin? = null

    /** 当前插件的运行时上下文；HTTP 请求构造 [Context] 时要用。 */
    internal var pluginContext: PluginContext? = null

    /** 本插件提供的认证实现；`onLoad` 之后取一次，随停用清空。 */
    internal var authenticator: Authenticator? = null

    /** 本插件提供的授权实现；`onLoad` 之后取一次，随停用清空。 */
    internal var authorizer: Authorizer? = null

    /** 当前插件 id 与 Host 收件箱；进入 Worker 时一次性填好，之后只读。 */
    internal var pluginId: ULong = 0uL
    internal var hostInbox: CPointer<KeelQueue>? = null

    /** Host 能力表；句柄表等纯 C 函数指针从这里取。 */
    internal var hostApi: CPointer<KeelHostApi>? = null

    /** KSP 生成的 `@PublicApi` 初始化 / 释放入口；停用时清空。 */
    internal var generatedPublicApi: GeneratedPublicApi? = null

    /** KSP 生成的 `@Inject` 注入器；每次进入运行时重置。 */
    internal var generatedInjector: GeneratedInjector = GeneratedInjector.Empty

    /** 本插件的收件箱；阻塞式服务调用等应答时要在这里重入事件泵。 */
    internal var inbox: CPointer<KeelQueue>? = null

    /**
     * 构造插件实例并回填 C 侧的事件分发表。
     *
     * @param api  Host 传给 `keel_plugin_bootstrap` 的能力表，由 C 侧填好
     * @param out  分发表，C 侧在 START 之后用它转发所有事件
     * @param generated KSP 生成的路由集合（固定名 `KeelPluginRoutes`），没有控制器时是空实现
     * @param publicApi KSP 生成的 `@PublicApi` 注册表（固定名 `KeelPluginPublicApi`）
     * @param injector KSP 生成的 `@Inject` 注入器（固定名 `KeelPluginInjector`）
     * @param factory 创建插件实例（KSP 生成，指向 `@KeelPluginMain` 的类）
     * @return `KeelStatus`；C 侧据此回投 COMPLETE
     */
    fun enter(
        api: CPointer<KeelPluginApi>?,
        out: CPointer<KeelPluginHandlers>?,
        generated: GeneratedRoutes? = null,
        publicApi: GeneratedPublicApi = GeneratedPublicApi.Empty,
        injector: GeneratedInjector = GeneratedInjector.Empty,
        factory: () -> Plugin,
    ): UInt {
        if (api == null || out == null) return KEEL_ERR_INVALID
        if (api.pointed.abi_version != KEEL_ABI_VERSION) return KEEL_ERR_UNSUPPORTED

        // 本线程就是插件 Worker：先置标记，后续 WorkerOnly 判定与 onWorker 都依赖它
        PluginThreads.markWorker()

        val pluginId = api.pointed.plugin_id
        PluginWorker.pluginId = pluginId
        val host = api.pointed.host
        PluginWorker.hostApi = host
        PluginWorker.hostInbox = host?.pointed?.host_inbox
        PluginWorker.inbox = api.pointed.inbox
        PluginCapabilities.databaseApi = host?.pointed?.database
        PluginCapabilities.databaseHandle = host?.pointed?.database_handle
        PluginCapabilities.databaseDialect = host?.pointed?.database_dialect?.toKString()
        val features = host?.pointed?.database_features
        val featureCount = host?.pointed?.database_feature_count?.toInt() ?: 0
        PluginCapabilities.databaseFeatures =
            if (features == null || featureCount <= 0) emptyList()
            else (0 until featureCount).mapNotNull { index -> features[index]?.toKString() }
        // 脚本函数表由 Host 在启动插件前挂好；插件在整个生命周期里复用同一个实例
        PluginCapabilities.scriptLua = host?.pointed?.script_lua
        PluginCapabilities.scriptJs = host?.pointed?.script_js
        val logger = NativePluginLogger(api.pointed.host, pluginId)
        Log.install(logger)
        Log.installHistory(PluginLogSource)
        // 调试会话里本 image 也要有一条通道：模块名用 manifest id，与位置表首行对齐
        attachDebugAgent()
        WorkerScheduler.reset()
        WorkerScope.reset()
        val metadata = try {
            ServiceWire.decode(
                PluginMetadata.serializer(),
                callHost(HostSubjects.PLUGIN_INFO.toULong(), ByteArray(0)),
            )
        } catch (e: Throwable) {
            // 元信息只用于日志 / 诊断，读不到不应阻止插件启动
            Log.warn("插件元信息读取失败：${e.message}")
            PluginMetadata(id = pluginId.toString(), name = "", version = "", entry = "")
        }
        // 资源目录在 onLoad 之前拿到：插件把临时文件、物化产物都写在那里
        val cacheDir = try {
            ServiceWire.decode(
                CacheDirReply.serializer(),
                callHost(HostSubjects.CACHE_DIR.toULong(), ByteArray(0)),
            ).path
        } catch (e: Throwable) {
            Log.error("插件缓存目录分配失败", cause = e)
            return KEEL_ERR_FAILED
        }
        // 持久化目录同样在 onLoad 之前拿到：它跨重启稳定，插件可以立即建库 / 建索引
        val dataDir = try {
            ServiceWire.decode(
                DataDirReply.serializer(),
                callHost(HostSubjects.DATA_DIR.toULong(), ByteArray(0)),
            ).path
        } catch (e: Throwable) {
            Log.error("插件数据目录分配失败", cause = e)
            return KEEL_ERR_FAILED
        }
        val context = PluginContextImpl(metadata, logger, cacheDir, dataDir)
        PluginWorker.pluginContext = context

        return try {
            PluginRoutes.reset()
            PluginWebSockets.reset()
            PublicApiObjects.reset()
            PublicApiBridge.install(PublicApiObjects)
            val instance = factory()
            // onLoad / onEnable 期间可能已经收到事件（例如服务回包），先登记实例
            plugin = instance
            instance.onLoad(context)
            // 生成的 @PublicApi 注册放在 onLoad 之后、onEnable 之前：
            // 此时插件已持有上下文，其它插件也还没机会调用它
            generatedPublicApi = publicApi
            // 每次进入运行时都清空目标；setup 里会对插件本体与单例提供者重新注入
            generatedInjector = injector
            injector.reset()
            publicApi.setup(instance, context)
            // Host 只在 manifest 声明了对应 provides 时才会向本插件发起 SPI 请求
            authenticator = instance.authenticator()
            authorizer = instance.authorizer()
            // 手写路由先入表，生成的控制器路由后入表（同 routeId 由生成侧覆盖）
            generated?.let { PluginRoutes.applyGenerated(it) }
            instance.onEnable()
            PluginRoutes.publish()
            PluginResources.publish()
            // 入站调用会话的失联检查：全插件共用一条定时协程
            CallRegistry.startWatchdog()
            out.pointed.on_event = staticCFunction(::dispatch)
            KEEL_OK
        } catch (e: Throwable) {
            // 启动失败时实例不完整，不能让后续 SHUTDOWN 走到 onDisable
            plugin = null
            generatedPublicApi = null
            generatedInjector = GeneratedInjector.Empty
            authenticator = null
            authorizer = null
            Log.error("插件生命周期失败", cause = e)
            KEEL_ERR_FAILED
        }
    }

    /** Host 通知其它插件启停后重新注入：让跨插件单例代理指向最新提供者。 */
    internal fun refreshInjections() {
        val context = pluginContext ?: return
        runCatching { generatedInjector.refresh(context) }
            .onFailure { Log.warn("依赖重新注入失败：${it.message}") }
    }

    internal fun disable() {        // 先让其它线程上的在途反向请求立即结束，再走生命周期；避免业务协程永久挂起
        WorkerBroker.cancelAll()
        val instance = plugin
        instance?.onDisable()
        // 与 setup 对称：释放钩子在 onDisable 之后、本地表清空之前执行
        if (instance != null) generatedPublicApi?.release(instance)
        generatedPublicApi = null
        generatedInjector.reset()
        generatedInjector = GeneratedInjector.Empty
        plugin = null
        pluginContext = null
        authenticator = null
        authorizer = null
        PluginCapabilities.databaseApi = null
        PluginCapabilities.databaseHandle = null
        PluginCapabilities.databaseDialect = null
        PluginCapabilities.databaseFeatures = emptyList()
        PluginCapabilities.scriptLua = null
        PluginCapabilities.scriptJs = null
        PluginRoutes.reset()
        PluginWebSockets.reset()
        PluginResources.reset()
        PublicApiObjects.reset()
        CallRegistry.reset()
        SharedStreams.reset()
        SharedHandles.reset()
        LogSubscriptions.reset()
        WorkerScheduler.reset()
        WorkerScope.reset()
    }

    /**
     * 调试会话里接上本 image 的通道。
     *
     * 模块名要问 Host（manifest id 才是位置表首行的值），所以这里走一次普通 Host 请求；
     * 不在调试会话时只读一个环境变量，没有额外开销。
     */
    private fun attachDebugAgent() {
        val port = Debug.requestedPort() ?: return
        val module = runCatching {
            callHost(HostSubjects.DEBUG_MODULE.toULong(), ByteArray(0)).decodeToString()
        }.getOrNull() ?: return
        runCatching { Debug.attach(port, module) }
            .onFailure { Log.warn("调试通道接入失败：${it.message}") }
    }
}

/** 已经告警过的事件类型；只在 Worker 线程访问。 */
private val warnedKinds = mutableSetOf<Int>()

/**
 * 事件分发入口；`on_event` 不能捕获状态，所以放在顶层。
 *
 * 目前处理 SHUTDOWN 与健康检查 PING；其它事件显式告警一次，
 * 避免「发了没人管」还查不到线索。
 */
private fun dispatch(event: CPointer<KeelEvent>?) {
    val e = event?.pointed ?: return
    try {
        dispatchEvent(e)
    } catch (t: Throwable) {
        // 异常绝不能让 staticCFunction 抛回 C 侧，否则整个进程 terminate。
        // COMMAND 的错误回投给 Host，由 Host 统一打印完整错误链；其余事件没有回包，只能本地记录。
        if (e.kind == KEEL_EVENT_COMMAND.toUShort()) {
            replyError(e, t)
        } else {
            Log.error("事件处理失败（kind=${e.kind}）", cause = t)
        }
    }
}

internal fun dispatchEvent(e: KeelEvent) {
    // 调试会话：每个事件进来时顺手处理控制帧，空闲时只是一次原子读
    Debug.poll()

    // 事件边界：再往上都是 keel-api 自己的代码（没有插桩），用调用点标一帧，
    // 调试器的栈才能显示「谁在服务这个事件」
    val bridge = Debug.enterBridge(Log.site())
    // 命中时把这个事件的 correlation 带出去，IDE 用它找等待方（跨 image 拼栈）
    val previous = Debug.serving(e.correlation.toLong())
    try {
        dispatchEventBody(e)
    } finally {
        Debug.serving(previous)
        Debug.exitBridge(bridge)
    }
}

private fun dispatchEventBody(e: KeelEvent) {
    val kind = e.kind.toInt()
    when (kind) {
        KEEL_EVENT_SHUTDOWN.toInt() -> PluginWorker.disable()

        KEEL_EVENT_COMPLETE.toInt() -> {
            // 反向请求的回包：等待方可能在任意插件线程上；已超时 / 取消的直接丢弃
            WorkerBroker.complete(e.correlation, e.status, payloadOf(e))
        }

        KEEL_EVENT_DISPOSE.toInt() -> {
            // 句柄引用归零：由拥有者在本线程回收 StableRef
            if (!SharedHandles.onDispose(e.subject)) warnOnce(kind)
        }

        KEEL_EVENT_COMMAND.toInt() -> when (e.subject) {
            KEEL_SUBJECT_PING.toULong() -> replyComplete(e, KEEL_OK.toInt())
            KEEL_SUBJECT_TIMER.toULong() -> WorkerScheduler.tick()
            KEEL_SUBJECT_HTTP.toULong() -> handleHttp(e)
            KEEL_SUBJECT_HTTP_STREAM_PULL.toULong() -> handleHttpStreamPull(e)
            KEEL_SUBJECT_HTTP_STREAM_CLOSE.toULong() -> handleHttpStreamClose(e)
            KEEL_SUBJECT_RESOURCE_RESOLVE.toULong() -> handleResourceResolve(e)
            KEEL_SUBJECT_RESOURCE_PULL.toULong() -> handleResourcePull(e)
            KEEL_SUBJECT_RESOURCE_CLOSE.toULong() -> handleResourceClose(e)
            KEEL_SUBJECT_CONSOLE.toULong() -> PluginConsole.handle(e)
            HostSubjects.SHARED_CALL.toULong() -> handleSharedCall(e)
            HostSubjects.PUBLIC_API_CREATE.toULong() -> handleSharedCreate(e)
            HostSubjects.SHARED_STREAM_PULL.toULong() -> handleSharedStreamPull(e)
            HostSubjects.SHARED_STREAM_CLOSE.toULong() -> handleSharedStreamClose(e)
            HostSubjects.CALL_PING.toULong() -> handleCallPing(e)
            HostSubjects.CALL_PONG.toULong() -> handleCallPong(e)
            HostSubjects.CALL_RST.toULong() -> handleCallRst(e)
            KEEL_SUBJECT_AUTHN.toULong() -> handleAuthn(e)
            KEEL_SUBJECT_AUTHZ.toULong() -> handleAuthz(e)
            KEEL_SUBJECT_LOG_WAKE.toULong() -> LogSubscriptions.signal(e.correlation.toLong())
            KEEL_SUBJECT_MESSAGE.toULong() -> handleMessage(e)
            HostSubjects.UI_CALL.toULong() -> handleUiCall(e)
            HostSubjects.INJECT_REFRESH.toULong() -> {
                PluginWorker.refreshInjections()
                if (e.correlation != 0uL) replyComplete(e, KEEL_OK.toInt())
            }
            HostSubjects.WS_OPEN.toULong() -> PluginWebSockets.open(payloadOf(e))
            HostSubjects.WS_FRAME.toULong() -> PluginWebSockets.frame(payloadOf(e))
            HostSubjects.WS_CLOSE.toULong() -> PluginWebSockets.close(payloadOf(e))
            else -> warnOnce(kind)
        }

        else -> warnOnce(kind)
    }
}

/** 处理其它插件经 Host 转来的消息：通知不回包，请求回 COMPLETE。 */
private fun handleMessage(event: KeelEvent) {
    val message = try {
        MessageWire.decode(payloadOf(event))
    } catch (t: Throwable) {
        if (event.correlation == 0uL) {
            Log.error("插件消息无法解码", cause = t)
        } else {
            replyError(event, IllegalArgumentException("插件消息无法解码", t))
        }
        return
    }

    val reply = try {
        PluginWorker.plugin?.onMessage(message)
    } catch (t: Throwable) {
        if (event.correlation == 0uL) {
            Log.error("onMessage 处理失败（channel=${message.channel}）", cause = t)
            return
        }
        replyError(event, t)
        return
    }

    if (event.correlation == 0uL) return
    if (reply == null) {
        replyError(event, IllegalArgumentException("插件未处理消息：channel=${message.channel}"))
        return
    }
    replyCompleteWithPayload(event, reply)
}

/** 把错误编码成信封回给 Host；Host 侧据此重建 `KeelRemoteException`。 */
private fun replyError(request: KeelEvent, error: Throwable) {
    val payload = error.toKeelError(plugin = PluginWorker.pluginId.toString())
    replyCompleteWithPayload(
        request,
        Json.encodeToString(payload).encodeToByteArray(),
        KEEL_ERR_FAILED.toInt(),
    )
}

private fun warnOnce(kind: Int) {
    if (warnedKinds.add(kind)) {
        Log.warn("插件暂不处理事件 kind=$kind（分发尚未接入）")
    }
}

/** 回一条无载荷的 COMPLETE，correlation / subject 原样带回。 */
private fun replyComplete(request: KeelEvent, status: Int) {
    val inbox = PluginWorker.hostInbox ?: return
    memScoped {
        val out = alloc<KeelEvent>()
        keel_event_init(out.ptr)
        out.size = sizeOf<KeelEvent>().toUInt()
        out.kind = KEEL_EVENT_COMPLETE.toUShort()
        out.source = PluginWorker.pluginId
        out.target = 0uL
        out.correlation = request.correlation
        out.subject = request.subject
        out.status = status
        if (keel_queue_push(inbox, out.ptr, HOST_PUSH_TIMEOUT_MS) != KEEL_OK) {
            Log.warn("COMPLETE 回包未能投递（subject=${request.subject}）", tag = "HostLink")
        }
    }
}

/**
 * 处理 Host 转来的 HTTP 请求：复制载荷后立刻回事件循环，业务在 [WorkerScope]（compute）上跑。
 *
 * Worker 只做一次字节复制与 `launch`，不再 `runBlocking`；因此 1k 并发请求不会在
 * 单线程上串行执行，也不会把事件泵卡住。回包从 compute 线程直接投递 Host 收件箱
 * （C 队列线程安全），不要求回到 Worker。
 *
 * release 构建里挂起后取 `Json` 伴生对象会得到 null，所以在 Worker 上一开始就抓一份实例，
 * 协程里只用这个局部值。
 */
private fun handleHttp(event: KeelEvent) {
    val bytes = payloadOf(event)
    val correlation = event.correlation
    val subject = event.subject
    val json = Json

    WorkerScope.launch {
        val request = try {
            json.decodeFromString<HttpRouteRequest>(bytes.decodeToString())
        } catch (e: Throwable) {
            Log.error("HTTP 请求载荷无法解码", cause = e)
            replyHttp(
                json,
                correlation,
                subject,
                PluginRoutes.toWire(HttpResponse(status = 400, body = ResponseBody.Text("bad request"))),
            )
            return@launch
        }

        val plugin = PluginWorker.pluginContext
        if (plugin == null) {
            replyHttp(
                json,
                correlation,
                subject,
                PluginRoutes.toWire(
                    HttpResponse(status = 503, body = ResponseBody.Text("plugin context is not ready")),
                ),
            )
            return@launch
        }

        // 业务异常自带 HTTP 状态码：在这里就地转成响应，不能让它走错误信封被统一当成 500
        val response = try {
            PluginRoutes.dispatch(
                plugin = plugin,
                routeId = request.routeId,
                request = request.request,
                pathParameters = request.pathParameters,
                user = request.user,
            )
        } catch (e: ApiException) {
            apiErrorResponse(e)
        } catch (e: CancellationException) {
            // 停用：scope 已经取消，不再制造回包
            throw e
        } catch (e: Throwable) {
            Log.error("HTTP 处理失败（route=${request.routeId}）", cause = e)
            HttpResponse(
                status = 500,
                body = ResponseBody.Text(e.message ?: "plugin error"),
            )
        }
        replyHttp(json, correlation, subject, PluginRoutes.toWire(response))
    }
}

/** 把一次 HTTP 响应编码成 COMPLETE 回包。 */
private fun replyHttp(json: Json, correlation: ULong, subject: ULong, wire: HttpRouteResponse) {
    replyCompleteWithPayload(subject, correlation, json.encodeToString(wire).encodeToByteArray())
}

/**
 * Host 拉取流式响应的下一块。
 *
 * 拉取可能等 Flow 产生数据（例如 SSE 空闲），放到 compute 线程挂起等待，
 * 事件泵继续处理其它请求；没有数据时回 `pending`，Host 会继续拉取。
 */
private fun handleHttpStreamPull(event: KeelEvent) {
    val pull = ServiceWire.decode(HttpStreamPull.serializer(), payloadOf(event))
    WorkerScope.launch {
        try {
            val chunk = HttpStreams.pull(pull.streamId)
            replyCompleteWithPayload(event, HttpStreamWire.encode(chunk))
        } catch (e: CancellationException) {
            // 插件停用：不再制造回包
            throw e
        } catch (t: Throwable) {
            replyError(event, t)
        }
    }
}

/** 客户端断开 / 写出结束：取消 Flow 并回包确认。 */
private fun handleHttpStreamClose(event: KeelEvent) {
    val pull = ServiceWire.decode(HttpStreamPull.serializer(), payloadOf(event))
    HttpStreams.close(pull.streamId)
    replyComplete(event, KEEL_OK.toInt())
}

/** Host 查询资源元数据；resolve 可能读盘 / 查库，放到 compute 上挂起等待。 */
private fun handleResourceResolve(event: KeelEvent) {
    val request = ServiceWire.decode(ResourceResolveRequest.serializer(), payloadOf(event))
    WorkerScope.launch {
        try {
            val meta = PluginResources.resolve(request.mountId, request.name)
            replyCompleteWithPayload(event, ServiceWire.encode(ResourceMeta.serializer(), meta))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            replyError(event, t)
        }
    }
}

/** Host 拉取资源内容；首次拉取会 resolve + open，后续沿用会话。 */
private fun handleResourcePull(event: KeelEvent) {
    val request = ServiceWire.decode(ResourcePullRequest.serializer(), payloadOf(event))
    WorkerScope.launch {
        try {
            val reply = PluginResources.pull(request)
            replyCompleteWithPayload(event, ResourcePullWire.encode(reply))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            replyError(event, t)
        }
    }
}

/** 客户端断开 / 写出结束：取消资源 Flow 并回包确认。 */
private fun handleResourceClose(event: KeelEvent) {
    val request = ServiceWire.decode(ResourceCloseRequest.serializer(), payloadOf(event))
    PluginResources.close(request.sessionId)
    replyComplete(event, KEEL_OK.toInt())
}

/** `ApiException` → 与 Host 一致的 `{data,code,msg}` 信封，状态码取自异常。 */
private fun apiErrorResponse(error: ApiException): HttpResponse =
    HttpResponse(
        status = error.status,
        body = ResponseBody.Text(
            text = buildJsonObject {
                put("data", JsonNull)
                put("code", JsonPrimitive(error.status))
                put("msg", JsonPrimitive(error.message.orEmpty()))
            }.toString(),
            contentType = "application/json; charset=utf-8",
        ),
    )

/** 处理 Host 转来的共享对象构造命令：用本地构造器建实例，回执里带生命周期标记。 */
private fun handleSharedCreate(event: KeelEvent) {
    val command = ServiceWire.decode(SharedCreateCommand.serializer(), payloadOf(event))
    val reply = PublicApiObjects.create(command)
    replyCompleteWithPayload(event, ServiceWire.encode(SharedCreateReply.serializer(), reply))
}

/**
 * 处理 Host 转来的共享对象调用：解码信封 → 本地 / 声明方分发 → 回包。
 *
 * 分发放到 compute 线程：长任务（AI 等）执行期间 Worker 泵仍能处理心跳与 RST，
 * 否则 PING 会排在长调用后面，被误判为“泵已死”。
 */
private fun handleSharedCall(event: KeelEvent) {
    val call = ServiceWire.decode(SharedCall.serializer(), payloadOf(event))
    val callerModule = event.source.toLong()
    val subject = event.subject
    val correlation = event.correlation
    val json = Json
    val context = if (call.callId.isEmpty()) {
        null
    } else {
        CallContext(
            callId = call.callId,
            rootCallId = call.rootCallId.ifEmpty { call.callId },
            parentCallId = call.parentCallId,
        )
    }

    // 先登记再启动：RST / PING 可能紧接着到达
    val job = WorkerScope.launch(start = CoroutineStart.LAZY) {
        try {
            val reply = PublicApiObjects.dispatch(call, callerModule)
            context?.let { CallRegistry.removeIncoming(it.callId) }
            replyCompleteWithPayload(subject, correlation, reply)
        } catch (e: CancellationException) {
            // 被 RST 或停用取消：不再制造回包
            context?.let { CallRegistry.removeIncoming(it.callId) }
            throw e
        } catch (t: Throwable) {
            context?.let { CallRegistry.removeIncoming(it.callId) }
            val payload = json
                .encodeToString(t.toKeelError(plugin = PluginWorker.pluginId.toString()))
                .encodeToByteArray()
            replyCompleteWithPayload(subject, correlation, payload, KEEL_ERR_FAILED.toInt())
        }
    }
    if (context != null) {
        CallRegistry.registerIncoming(context, callerModule, job)
    }
    job.start()
}

/** 调用方探活：续租入站会话并回 PONG。 */
private fun handleCallPing(event: KeelEvent) {
    val signal = ServiceWire.decode(CallSignal.serializer(), payloadOf(event))
    CallRegistry.touchIncoming(signal.callId)
    CallRegistry.sendPong(signal)
}

/** 提供方还活着：重置调用方的静默计时。 */
private fun handleCallPong(event: KeelEvent) {
    val signal = ServiceWire.decode(CallSignal.serializer(), payloadOf(event))
    CallRegistry.onPong(signal.callId)
}

/** 上游 / 下游中止：取消本地任务或让等待方抛出明确异常。 */
private fun handleCallRst(event: KeelEvent) {
    val signal = ServiceWire.decode(CallSignal.serializer(), payloadOf(event))
    CallRegistry.onRst(signal)
}

/**
 * Host 拉取共享流的下一块。
 *
 * 拉取可能等 Flow 产生数据，放到 compute 线程挂起等待；空闲时回 `pending`，
 * 调用方会继续拉取。
 */
private fun handleSharedStreamPull(event: KeelEvent) {
    val request = ServiceWire.decode(SharedStreamPullRequest.serializer(), payloadOf(event))
    WorkerScope.launch {
        try {
            val chunk = SharedStreams.pull(
                SharedStreamRef(request.handle, request.stream),
                request.maxBytes,
            )
            replyCompleteWithPayload(event, SharedStreamWire.encode(chunk))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            replyError(event, t)
        }
    }
}

/** 调用方关闭共享流：取消 Flow 收集并回包确认。 */
private fun handleSharedStreamClose(event: KeelEvent) {
    val ref = ServiceWire.decode(SharedStreamRef.serializer(), payloadOf(event))
    SharedStreams.close(ref)
    replyComplete(event, KEEL_OK.toInt())
}

/**
 * 处理来自 WebView 壳插件的 UI RPC 调用。
 *
 * 解码 `UiCallRequest` 后在插件协程里执行已注册的 `UiApiHandler`，
 * 再把 `UiCallReply` 作为同 correlation 的 COMPLETE 回给 Host，由 Host 转回调用方。
 */
private fun handleUiCall(event: KeelEvent) {
    val subject = event.subject
    val correlation = event.correlation
    val request = try {
        moe.lolosia.keel.ui.UiWire.decodeRequest(payloadOf(event))
    } catch (t: Throwable) {
        val reply = moe.lolosia.keel.ui.UiCallReply(
            callId = "",
            ok = false,
            error = moe.lolosia.keel.ui.UiError(400, "UI RPC 请求解码失败：${t.message}"),
        )
        replyCompleteWithPayload(subject, correlation, moe.lolosia.keel.ui.UiWire.encodeReply(reply))
        return
    }
    WorkerScope.launch {
        val reply = try {
            val router = moe.lolosia.keel.api.ui.PluginUiRuntime.router
                ?: throw IllegalStateException("插件尚未创建 UI 路由器")
            router.handle(request)
        } catch (t: Throwable) {
            moe.lolosia.keel.ui.UiCallReply(
                callId = request.callId,
                ok = false,
                error = moe.lolosia.keel.ui.UiError(500, t.message ?: "UI 调用失败"),
            )
        }
        replyCompleteWithPayload(subject, correlation, moe.lolosia.keel.ui.UiWire.encodeReply(reply))
    }
}

/** 处理 Host 的认证请求：交给插件提供的 [Authenticator]，回 `AuthnReply`。 */
private fun handleAuthn(event: KeelEvent) {
    val impl = PluginWorker.authenticator
        ?: error("插件没有提供 Authenticator，但 Host 发来了 AUTHN 请求")
    val request = ServiceWire.decode(AuthnRequest.serializer(), payloadOf(event))
    val reply = AuthnReply(runBlocking { impl.authenticate(request.token) })
    replyCompleteWithPayload(event, ServiceWire.encode(AuthnReply.serializer(), reply))
}

/** 处理 Host 的授权请求：交给插件提供的 [Authorizer]，回 `AuthzReply`。 */
private fun handleAuthz(event: KeelEvent) {
    val impl = PluginWorker.authorizer
        ?: error("插件没有提供 Authorizer，但 Host 发来了 AUTHZ 请求")
    val request = ServiceWire.decode(AuthzRequest.serializer(), payloadOf(event))
    val reply = AuthzReply(runBlocking { impl.snapshot(request.userId) })
    replyCompleteWithPayload(event, ServiceWire.encode(AuthzReply.serializer(), reply))
}

/** 读取事件载荷；无载荷时返回空数组，调用方统一按 CBOR 解码。 */
internal fun payloadOf(event: KeelEvent): ByteArray {
    val size = event.payload_size.toInt()
    if (size <= 0) return ByteArray(0)
    val source = event.payload ?: return ByteArray(0)
    // CPointer.readBytes 是 Kotlin 逐字节循环，debug 下每字节几百纳秒；这里走 C 的 memcpy
    return ByteArray(size).also { bytes ->
        bytes.usePinned { keel_payload_copy(it.addressOf(0), source, size.toUInt()) }
    }
}

/**
 * 投递到 Host 收件箱的等待上限。
 *
 * Host 收件箱有界；满了就等，让背压回到插件，而不是静默丢事件。
 * 日志走 [NativePluginLogger] 自己的 0 超时路径（日志可丢）。
 */
private const val HOST_PUSH_TIMEOUT_MS = 2000u

/** 向 Host 投一条事件（服务声明、反向请求、通知等）。 */
internal fun sendToHost(subject: ULong, payload: ByteArray, correlation: ULong = 0uL) {
    val inbox = PluginWorker.hostInbox ?: return
    val buffer = if (payload.isEmpty()) {
        null
    } else {
        val allocated = keel_payload_alloc(payload.size.toUInt()) ?: return
        payload.usePinned { keel_payload_copy(allocated, it.addressOf(0), payload.size.toUInt()) }
        allocated
    }

    memScoped {
        val out = alloc<KeelEvent>()
        keel_event_init(out.ptr)
        out.size = sizeOf<KeelEvent>().toUInt()
        out.kind = KEEL_EVENT_COMMAND.toUShort()
        out.source = PluginWorker.pluginId
        out.target = 0uL
        out.correlation = correlation
        out.subject = subject
        out.payload = buffer
        out.payload_size = payload.size.toUInt()
        if (buffer != null) {
            keel_event_set_default_release(out.ptr)
        }
        if (keel_queue_push(inbox, out.ptr, HOST_PUSH_TIMEOUT_MS) != KEEL_OK) {
            if (buffer != null) keel_event_release_default(null, out.ptr)
            Log.warn("发往 Host 的事件未能投递（subject=$subject）", tag = "HostLink")
        }
    }
}

/** 回一条带载荷的 COMPLETE；载荷用本二进制的 CRT 分配。 */
internal fun replyCompleteWithPayload(
    request: KeelEvent,
    payload: ByteArray,
    status: Int = KEEL_OK.toInt(),
) {
    replyCompleteWithPayload(request.subject, request.correlation, payload, status)
}

/** 按 subject / correlation 回 COMPLETE；供异步路径在 Worker 之外使用。 */
internal fun replyCompleteWithPayload(
    subject: ULong,
    correlation: ULong,
    payload: ByteArray,
    status: Int = KEEL_OK.toInt(),
) {
    val inbox = PluginWorker.hostInbox ?: return
    val buffer = if (payload.isEmpty()) {
        null
    } else {
        val allocated = keel_payload_alloc(payload.size.toUInt()) ?: return
        payload.usePinned { keel_payload_copy(allocated, it.addressOf(0), payload.size.toUInt()) }
        allocated
    }

    memScoped {
        val out = alloc<KeelEvent>()
        keel_event_init(out.ptr)
        out.size = sizeOf<KeelEvent>().toUInt()
        out.kind = KEEL_EVENT_COMPLETE.toUShort()
        out.source = PluginWorker.pluginId
        out.target = 0uL
        out.correlation = correlation
        out.subject = subject
        out.status = status
        out.payload = buffer
        out.payload_size = payload.size.toUInt()
        if (buffer != null) {
            keel_event_set_default_release(out.ptr)
        }
        if (keel_queue_push(inbox, out.ptr, HOST_PUSH_TIMEOUT_MS) != KEEL_OK) {
            if (buffer != null) keel_event_release_default(null, out.ptr)
            Log.warn("COMPLETE 回包未能投递（subject=$subject）", tag = "HostLink")
        }
    }
}
