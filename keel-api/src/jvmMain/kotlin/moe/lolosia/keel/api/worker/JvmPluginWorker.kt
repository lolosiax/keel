package moe.lolosia.keel.api.worker

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.Plugin
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.PluginMetadata
import moe.lolosia.keel.api.auth.AuthnReply
import moe.lolosia.keel.api.auth.AuthnRequest
import moe.lolosia.keel.api.auth.AuthzReply
import moe.lolosia.keel.api.auth.AuthzRequest
import moe.lolosia.keel.api.host.CacheDirReply
import moe.lolosia.keel.api.host.DataDirReply
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.messaging.Message
import moe.lolosia.keel.api.messaging.MessageWire
import moe.lolosia.keel.api.res.ResourceCloseRequest
import moe.lolosia.keel.api.res.ResourcePullRequest
import moe.lolosia.keel.api.res.ResourcePullWire
import moe.lolosia.keel.api.res.ResourceResolveRequest
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.GeneratedInjector
import moe.lolosia.keel.api.share.GeneratedPublicApi
import moe.lolosia.keel.api.share.PublicApiBridge
import moe.lolosia.keel.api.share.SharedCall
import moe.lolosia.keel.api.share.SharedCreateCommand
import moe.lolosia.keel.api.share.SharedCreateReply
import moe.lolosia.keel.api.share.SharedStreamPullRequest
import moe.lolosia.keel.api.share.SharedStreamRef
import moe.lolosia.keel.api.share.SharedStreamWire
import moe.lolosia.keel.api.share.SharedStreams
import moe.lolosia.keel.api.web.ApiException
import moe.lolosia.keel.api.web.GeneratedRoutes
import moe.lolosia.keel.api.web.HttpResponse
import moe.lolosia.keel.api.web.HttpRouteRequest
import moe.lolosia.keel.api.web.HttpRouteResponse
import moe.lolosia.keel.api.web.HttpStreamPull
import moe.lolosia.keel.api.web.HttpStreamWire
import moe.lolosia.keel.api.web.ResponseBody
import moe.lolosia.keel.abi.jvm.KeelHostBridge
import moe.lolosia.keel.abi.jvm.KeelPluginRuntime
import moe.lolosia.keel.abi.jvm.KeelProtocol

private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/**
 * JVM 调试回路的插件入口。
 *
 * Host 在自己的 Worker 线程上通过反射调用 [enterJvm]：完成元信息读取、上下文构造与
 * `onLoad` / `onEnable`，返回入站句柄 [KeelPluginRuntime]；同一个线程随后调用
 * `awaitTermination()` 进入事件循环。
 */
object JvmPluginWorker {

    /**
     * @param bridge Host 提供的字节通道
     * @param mainClassName `@KeelPluginMain` 的类名
     * @param routes KSP 生成的 `KeelPluginRoutes`（可为空）
     * @param publicApi KSP 生成的 `KeelPluginPublicApi`（可为空）
     * @param injector KSP 生成的 `KeelPluginInjector`（可为空）
     */
    @JvmStatic
    fun enterJvm(
        bridge: KeelHostBridge,
        mainClassName: String,
        routes: Any?,
        publicApi: Any?,
        injector: Any?,
    ): KeelPluginRuntime {
        JvmThreads.markWorker()
        JvmWorker.bridge = bridge
        val logger = JvmPluginLogger()
        Log.install(logger)
        Log.installHistory(JvmLogSource)

        val metadata = try {
            ServiceWire.decode(
                PluginMetadata.serializer(),
                JvmHostLink.request(HostSubjects.PLUGIN_INFO, ByteArray(0)),
            )
        } catch (e: Throwable) {
            Log.warn("插件元信息读取失败：${e.message}")
            PluginMetadata(id = bridge.pluginId.toString(), name = "", version = "", entry = "")
        }
        JvmWorker.metadata = metadata

        val cacheDir = ServiceWire.decode(
            CacheDirReply.serializer(),
            JvmHostLink.request(HostSubjects.CACHE_DIR, ByteArray(0)),
        ).path
        val dataDir = ServiceWire.decode(
            DataDirReply.serializer(),
            JvmHostLink.request(HostSubjects.DATA_DIR, ByteArray(0)),
        ).path

        val context = JvmPluginContext(metadata, logger, cacheDir, dataDir)
        JvmWorker.context = context

        JvmRoutes.reset()
        JvmResources.reset()
        JvmPublicApi.reset()
        JvmHttpStreams.reset()
        JvmWebSockets.reset()
        SharedStreams.reset()
        PublicApiBridge.install(JvmPublicApi)

        val loader = Thread.currentThread().contextClassLoader
            ?: JvmPluginWorker::class.java.classLoader
        val pluginClass = Class.forName(mainClassName, true, loader)
        val instance = pluginClass.getDeclaredConstructor().newInstance() as Plugin
        JvmWorker.plugin = instance

        // Native 的 Worker 入口由 KSP 写入 OrmMetaBootstrap.install()；JVM 没有 C 入口，
        // 这里按类名反射触发同一份登记。没有实体时生成物不存在，忽略即可。
        val ormBootstrap = runCatching {
            Class.forName("moe.lolosia.keel.orm.generated.OrmMetaBootstrap", true, loader)
        }.getOrNull()
        if (ormBootstrap != null) {
            // Kotlin `object`：install() 是实例方法，入口在静态 INSTANCE 字段上
            val target = ormBootstrap.getField("INSTANCE").get(null)
            ormBootstrap.getMethod("install").invoke(target)
        }

        instance.onLoad(context)

        val generatedPublicApi = (publicApi as? GeneratedPublicApi) ?: GeneratedPublicApi.Empty
        val generatedInjector = (injector as? GeneratedInjector) ?: GeneratedInjector.Empty
        JvmWorker.generatedPublicApi = generatedPublicApi
        JvmWorker.generatedInjector = generatedInjector
        generatedInjector.reset()
        generatedPublicApi.setup(instance, context)

        JvmWorker.authenticator = instance.authenticator()
        JvmWorker.authorizer = instance.authorizer()

        (routes as? GeneratedRoutes)?.let { JvmRoutes.applyGenerated(it) }
        instance.onEnable()
        JvmRoutes.publish()
        JvmResources.publish()

        JvmWorker.running = true
        return JvmRuntimeHandle()
    }

    private class JvmRuntimeHandle : KeelPluginRuntime {

        private val stopped = AtomicBoolean(false)

        override fun deliver(
            type: Int,
            subject: Long,
            correlation: Long,
            status: Int,
            source: Long,
            payload: ByteArray,
        ) {
            JvmWorker.enqueue(JvmItem.Event(type, subject, correlation, status, source, payload))
        }

        override fun shutdown() {
            if (!stopped.compareAndSet(false, true)) return
            JvmWorker.enqueue(
                JvmItem.Event(
                    KeelProtocol.EVENT_SHUTDOWN,
                    0,
                    0,
                    KeelProtocol.STATUS_OK,
                    0,
                    ByteArray(0),
                ),
            )
        }

        override fun awaitTermination() {
            try {
                loop()
            } finally {
                JvmWorker.running = false
                JvmWorker.reset()
            }
        }

        private fun loop() {
            while (true) {
                val item = JvmWorker.queue.take()
                when (item) {
                    is JvmItem.Task -> item.block.run()
                    is JvmItem.Event -> {
                        if (item.type == KeelProtocol.EVENT_SHUTDOWN) {
                            disable()
                            return
                        }
                        dispatch(item)
                    }
                }
            }
        }
    }

    private fun disable() {
        val instance = JvmWorker.plugin
        runCatching { instance?.onDisable() }
            .onFailure { Log.error("onDisable 失败", cause = it) }
        if (instance != null) {
            runCatching { JvmWorker.generatedPublicApi.release(instance) }
                .onFailure { Log.warn("@PublicApi 释放失败：${it.message}") }
        }
        JvmRoutes.reset()
        JvmResources.reset()
        JvmHttpStreams.reset()
        JvmWebSockets.reset()
        SharedStreams.reset()
        JvmPublicApi.reset()
        JvmLogSubscriptions.reset()
    }

    private fun dispatch(event: JvmItem.Event) {
        when (event.type) {
            KeelProtocol.EVENT_COMMAND -> dispatchCommand(event)
            else -> Unit
        }
    }

    private fun dispatchCommand(event: JvmItem.Event) {
        when (event.subject) {
            KeelProtocol.SUBJECT_PING -> respond(event.correlation, ByteArray(0))
            KeelProtocol.SUBJECT_HTTP -> handleHttp(event)
            KeelProtocol.SUBJECT_HTTP_STREAM_PULL -> handleHttpStreamPull(event)
            KeelProtocol.SUBJECT_HTTP_STREAM_CLOSE -> handleHttpStreamClose(event)
            KeelProtocol.SUBJECT_RESOURCE_RESOLVE -> handleResourceResolve(event)
            KeelProtocol.SUBJECT_RESOURCE_PULL -> handleResourcePull(event)
            KeelProtocol.SUBJECT_RESOURCE_CLOSE -> handleResourceClose(event)
            KeelProtocol.SUBJECT_AUTHN -> handleAuthn(event)
            KeelProtocol.SUBJECT_AUTHZ -> handleAuthz(event)
            HostSubjects.WS_OPEN -> JvmWebSockets.open(event.payload)
            HostSubjects.WS_FRAME -> JvmWebSockets.frame(event.payload)
            HostSubjects.WS_CLOSE -> JvmWebSockets.close(event.payload)
            KeelProtocol.SUBJECT_MESSAGE -> handleMessage(event)
            HostSubjects.SHARED_CALL -> handleSharedCall(event)
            HostSubjects.PUBLIC_API_CREATE -> handleSharedCreate(event)
            HostSubjects.SHARED_STREAM_PULL -> handleSharedStreamPull(event)
            HostSubjects.SHARED_STREAM_CLOSE -> handleSharedStreamClose(event)
            HostSubjects.INJECT_REFRESH -> handleInjectRefresh(event)
            // 日志订阅唤醒：无载荷，correlation 是订阅 id；只恢复挂起，正文由 Flow 拉取
            KeelProtocol.SUBJECT_LOG_WAKE -> JvmLogSubscriptions.signal(event.correlation)
            else -> Log.warn("JVM 插件暂不处理 subject=${event.subject}，已忽略")
        }
    }

    private fun handleHttp(event: JvmItem.Event) {
        JvmWorker.scope.launch {
            val response = try {
                val request = json.decodeFromString<HttpRouteRequest>(event.payload.decodeToString())
                val context = JvmWorker.context
                    ?: return@launch respond(
                        event.correlation,
                        encode(json, HttpRouteResponse(503, body = ByteArray(0))),
                    )
                JvmRoutes.dispatch(
                    plugin = context,
                    routeId = request.routeId,
                    request = request.request,
                    pathParameters = request.pathParameters,
                    user = request.user,
                )
            } catch (e: ApiException) {
                apiErrorResponse(e)
            } catch (t: Throwable) {
                Log.error("HTTP 处理失败（correlation=${event.correlation}）", cause = t)
                HttpResponse(status = 500, body = ResponseBody.Text(t.message ?: "plugin error"))
            }
            respond(event.correlation, encode(json, JvmRoutes.toWire(response)))
        }
    }

    private fun handleHttpStreamPull(event: JvmItem.Event) {
        JvmWorker.scope.launch {
            try {
                val pull = ServiceWire.decode(HttpStreamPull.serializer(), event.payload)
                val chunk = JvmHttpStreams.pull(pull.streamId, 1024 * 1024)
                respond(event.correlation, HttpStreamWire.encode(chunk))
            } catch (t: Throwable) {
                fail(event.correlation, t)
            }
        }
    }

    private fun handleHttpStreamClose(event: JvmItem.Event) {
        runCatching {
            val pull = ServiceWire.decode(HttpStreamPull.serializer(), event.payload)
            JvmHttpStreams.close(pull.streamId)
        }
        respond(event.correlation, ByteArray(0))
    }

    private fun handleResourceResolve(event: JvmItem.Event) {
        JvmWorker.scope.launch {
            try {
                val request = ServiceWire.decode(ResourceResolveRequest.serializer(), event.payload)
                val meta = JvmResources.resolve(request.mountId, request.name)
                respond(
                    event.correlation,
                    ServiceWire.encode(moe.lolosia.keel.api.res.ResourceMeta.serializer(), meta),
                )
            } catch (t: Throwable) {
                fail(event.correlation, t)
            }
        }
    }

    private fun handleResourcePull(event: JvmItem.Event) {
        JvmWorker.scope.launch {
            try {
                val request = ServiceWire.decode(ResourcePullRequest.serializer(), event.payload)
                val reply = JvmResources.pull(request)
                respond(event.correlation, ResourcePullWire.encode(reply))
            } catch (t: Throwable) {
                fail(event.correlation, t)
            }
        }
    }

    private fun handleResourceClose(event: JvmItem.Event) {
        runCatching { ServiceWire.decode(ResourceCloseRequest.serializer(), event.payload) }
        respond(event.correlation, ByteArray(0))
    }

    private fun handleAuthn(event: JvmItem.Event) {
        val impl = JvmWorker.authenticator
            ?: return fail(event.correlation, IllegalStateException("插件没有提供 Authenticator"))
        JvmWorker.scope.launch {
            try {
                val request = ServiceWire.decode(AuthnRequest.serializer(), event.payload)
                val reply = AuthnReply(runBlocking { impl.authenticate(request.token) })
                respond(event.correlation, ServiceWire.encode(AuthnReply.serializer(), reply))
            } catch (t: Throwable) {
                fail(event.correlation, t)
            }
        }
    }

    private fun handleAuthz(event: JvmItem.Event) {
        val impl = JvmWorker.authorizer
            ?: return fail(event.correlation, IllegalStateException("插件没有提供 Authorizer"))
        JvmWorker.scope.launch {
            try {
                val request = ServiceWire.decode(AuthzRequest.serializer(), event.payload)
                val reply = AuthzReply(runBlocking { impl.snapshot(request.userId) })
                respond(event.correlation, ServiceWire.encode(AuthzReply.serializer(), reply))
            } catch (t: Throwable) {
                fail(event.correlation, t)
            }
        }
    }

    private fun handleMessage(event: JvmItem.Event) {
        JvmWorker.scope.launch {
            val message = try {
                MessageWire.decode(event.payload)
            } catch (t: Throwable) {
                return@launch fail(event.correlation, t)
            }
            val reply = try {
                JvmWorker.plugin?.onMessage(message)
            } catch (t: Throwable) {
                return@launch fail(event.correlation, t)
            }
            if (event.correlation == 0L) return@launch
            if (reply == null) {
                fail(event.correlation, IllegalArgumentException("插件未处理消息：${message.channel}"))
            } else {
                respond(event.correlation, reply)
            }
        }
    }

    private fun handleSharedCall(event: JvmItem.Event) {
        JvmWorker.scope.launch {
            try {
                val call = ServiceWire.decode(SharedCall.serializer(), event.payload)
                respond(event.correlation, JvmPublicApi.dispatch(call, event.source))
            } catch (t: Throwable) {
                fail(event.correlation, t)
            }
        }
    }

    private fun handleSharedCreate(event: JvmItem.Event) {
        JvmWorker.scope.launch {
            try {
                val command = ServiceWire.decode(SharedCreateCommand.serializer(), event.payload)
                val reply: SharedCreateReply = JvmPublicApi.createFromHost(command)
                respond(event.correlation, ServiceWire.encode(SharedCreateReply.serializer(), reply))
            } catch (t: Throwable) {
                fail(event.correlation, t)
            }
        }
    }

    private fun handleSharedStreamPull(event: JvmItem.Event) {
        JvmWorker.scope.launch {
            try {
                val request = ServiceWire.decode(SharedStreamPullRequest.serializer(), event.payload)
                val chunk = SharedStreams.pull(
                    SharedStreamRef(request.handle, request.stream),
                    request.maxBytes,
                )
                respond(event.correlation, SharedStreamWire.encode(chunk))
            } catch (t: Throwable) {
                fail(event.correlation, t)
            }
        }
    }

    private fun handleSharedStreamClose(event: JvmItem.Event) {
        runCatching {
            val ref = ServiceWire.decode(SharedStreamRef.serializer(), event.payload)
            SharedStreams.close(ref)
        }
        respond(event.correlation, ByteArray(0))
    }

    private fun handleInjectRefresh(event: JvmItem.Event) {
        val context = JvmWorker.context
        if (context != null) {
            runCatching { JvmWorker.generatedInjector.refresh(context) }
                .onFailure { Log.warn("依赖重新注入失败：${it.message}") }
        }
        if (event.correlation != 0L) respond(event.correlation, ByteArray(0))
    }

    private fun respond(correlation: Long, payload: ByteArray) {
        if (correlation == 0L) return
        JvmWorker.bridge?.respond(correlation, payload)
    }

    private fun fail(correlation: Long, error: Throwable) {
        if (correlation == 0L) {
            Log.error("异步事件处理失败", cause = error)
            return
        }
        JvmWorker.bridge?.fail(
            correlation,
            KeelProtocol.STATUS_FAILED,
            "${error::class.simpleName ?: "Throwable"}: ${error.message.orEmpty()}",
        )
    }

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

    private fun encode(json: Json, response: HttpRouteResponse): ByteArray =
        json.encodeToString(HttpRouteResponse.serializer(), response).encodeToByteArray()
}
