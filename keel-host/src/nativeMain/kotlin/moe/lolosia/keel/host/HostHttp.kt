package moe.lolosia.keel.host

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.*
import io.ktor.server.request.*
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.WebSockets
import io.ktor.utils.io.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.IO
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.TimeSource
import moe.lolosia.keel.abi.c.KEEL_OK
import moe.lolosia.keel.abi.c.KEEL_SUBJECT_HTTP
import moe.lolosia.keel.abi.c.KEEL_SUBJECT_HTTP_STREAM_CLOSE
import moe.lolosia.keel.abi.c.KEEL_SUBJECT_HTTP_STREAM_PULL
import moe.lolosia.keel.abi.c.KEEL_SUBJECT_PING
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.debug.Debug
import moe.lolosia.keel.api.error.KeelErrorEntry
import moe.lolosia.keel.api.error.KeelErrorPayload
import moe.lolosia.keel.api.error.KeelRemoteException
import moe.lolosia.keel.api.error.toKeelError
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.web.HttpRequest
import moe.lolosia.keel.api.web.HttpRouteRequest
import moe.lolosia.keel.api.web.HttpRouteResponse
import moe.lolosia.keel.api.web.HttpStreamPull
import moe.lolosia.keel.api.web.HttpStreamWire
import moe.lolosia.keel.host.auth.*
import moe.lolosia.keel.host.config.HostConfigs
import moe.lolosia.keel.host.middleware.MiddlewarePhase
import moe.lolosia.keel.host.middleware.MiddlewarePipeline
import moe.lolosia.keel.host.middleware.MiddlewareRequest
import moe.lolosia.keel.host.middleware.MiddlewareResult
import moe.lolosia.keel.host.middleware.MiddlewareSettings
import moe.lolosia.keel.host.plugin.HostEvent
import moe.lolosia.keel.host.plugin.HostPump
import moe.lolosia.keel.host.plugin.HostRequestBodies
import moe.lolosia.keel.host.plugin.PluginNames
import moe.lolosia.keel.host.res.HostSites
import moe.lolosia.keel.host.route.HostRoutes
import moe.lolosia.keel.host.route.RouteMatch
import moe.lolosia.keel.host.sse.HostSse
import moe.lolosia.keel.host.sse.HostSseContent
import moe.lolosia.keel.host.ws.HostWebSockets

/**
 * Host 独占的 HTTP 入口。
 *
 * - `/healthz`：Host 自身存活；
 * - `/ping`：经事件泵向插件发 PING 并等 COMPLETE；
 * - `/api/sse*`：插件推送通道；
 * - 其余路径：`/` 302 → 插件路由 → 站点挂载（仅 GET / HEAD）→ 404。
 *
 * 请求进入插件时，handler 用 `HostPump.request` 挂起（`suspendCancellableCoroutine`
 * 的等价语义），由泵线程投递并 resume；`ApplicationCall` / `Continuation` 不跨 ABI。
 */
internal object HostHttp {

    /** 流式响应单次拉取的最长等待；插件空闲时回 `pending`，Host 继续拉。 */
    private const val STREAM_PULL_TIMEOUT_MS = 30_000L

    /** 普通请求等待插件应答的上限。 */
    private const val REQUEST_TIMEOUT_MS = 30_000L

    /**
     * 带在途请求体的请求等待插件应答的上限。
     *
     * 边收边处理时插件要等客户端上传完才可能应答，30 秒对大文件明显不够；
     * 1 GiB 按 2 MiB/s 也要 8 分钟以上。
     */
    private const val STREAMING_REQUEST_TIMEOUT_MS = 10 * 60 * 1000L

    /** SSE 握手：`POST /api/sse` 必须带 `x-upgrade: event-source`。 */
    private const val SSE_UPGRADE_HEADER = "x-upgrade"
    private const val SSE_UPGRADE_VALUE = "event-source"

    /** 建流请求的查询参数名。 */
    private const val SSE_ID_PARAM = "eventSourceId"

    /** 插件可能比 Host 新：多出来的错误信封字段直接忽略，不要解不出来。 */
    private val JsonLenient = Json { ignoreUnknownKeys = true }

    private var engine: EmbeddedServer<*, *>? = null

    /** 实际绑定的端口；`port=0` 时由 Ktor 分配。 */
    private var boundPort: Int = 0

    /**
     * 试探 `host:port` 是否可绑定；占用时返回 false。
     *
     * Ktor CIO 绑定失败是在引擎内部协程里抛的未捕获异常，K/N 上会直接终止进程，
     * 所以换端口之前先用一次短连接试探，避免触发那条路径。
     */
    fun canBind(host: String, port: Int): Boolean {
        if (port == 0) return true
        val selector = SelectorManager(Dispatchers.IO)
        return try {
            val socket = runBlocking { aSocket(selector).tcp().bind(hostname = host, port = port) }
            socket.close()
            true
        } catch (_: Throwable) {
            false
        } finally {
            selector.close()
        }
    }

    /**
     * 启动并立即返回实际监听端口；重复调用无副作用（返回已绑定的端口）。
     *
     * 绑定失败会抛异常之前先停掉半启动的引擎，调用方可以换端口重试。
     */
    fun start(port: Int, host: String, pingPluginId: ULong?): Int {
        if (engine != null) return boundPort

        // 日志镜像到 SSE：只在 HTTP 启用时安装，避免无 SSE 的进程多做一次回调判断
        HostSseLogBridge.install()

        // 内置中间件来自 application.yaml 的 middleware.*；每次启动重装，配置缺失时不生效
        MiddlewareSettings.install(HostConfigs.mainlineConfig())

        val listenPort = port
        val environment = applicationEnvironment {
            log = KtorLogBridge
        }

        val server = embeddedServer(
            CIO,
            environment,
            configure = {
                connectors.add(
                    EngineConnectorBuilder().apply {
                        this.host = host
                        this.port = listenPort
                    },
                )
            },
        ) {
            // 前端 dev server / CDN 与 API 不同源，浏览器会先发预检。
            // 必须早于入站日志与路由注册：预检没有 Authorization，也不该被 401 拦掉。
            install(CORS) {
                allowMethod(HttpMethod.Options)
                allowMethod(HttpMethod.Put)
                allowMethod(HttpMethod.Delete)
                allowMethod(HttpMethod.Patch)
                allowHeader(HttpHeaders.Authorization)
                // 同时打开 allowNonSimpleContentTypes，否则 JSON 请求的预检会被拒
                allowHeader(HttpHeaders.ContentType)
                // 前端取头像会显式带 `Cache-Control: no-cache`，它不是简单头
                allowHeader(HttpHeaders.CacheControl)
                // SSE 握手：`POST /api/sse` 带 `x-upgrade: event-source`，会触发预检
                allowHeader("x-upgrade")
                // 资源请求的 Range / 条件请求是跨源前端会读的响应头
                exposeHeader(HttpHeaders.ETag)
                exposeHeader(HttpHeaders.ContentRange)
                exposeHeader(HttpHeaders.AcceptRanges)
                exposeHeader(HttpHeaders.LastModified)
                allowNonSimpleContentTypes = true
                anyHost()
            }

            // WebSocket 握手与帧编解码；业务帧仍由插件处理，Host 只做转发
            install(WebSockets) {
                // 单帧上限：限制一次内存分配；更大的消息应在应用层分片
                maxFrameSize = 16L * 1024 * 1024
            }

            // 入站 / 出站日志：模块列固定 HTTP IN / HTTP OUT [status]，来源列是客户端地址
            intercept(ApplicationCallPipeline.Monitoring) {
                val mark = TimeSource.Monotonic.markNow()
                val remote = remoteInfoOf(call)
                val method = call.request.httpMethod.value
                val path = call.request.path()
                val trace = HostMetrics.begin(
                    method = method,
                    path = path,
                    clientIp = clientIpOf(call),
                    host = call.request.headers[HttpHeaders.Host].orEmpty(),
                )
                call.attributes.put(HostRequestTraceKey, trace)

                // P1 ingress：在读取请求体之前执行，限流 / 拒绝可以完全不碰 body
                val ingress = MiddlewarePipeline.ingress(middlewareRequest(MiddlewarePhase.INGRESS, call, trace))
                if (ingress is MiddlewareResult.Respond || ingress is MiddlewareResult.Reject) {
                    respondMiddleware(call, ingress)
                    val status = call.response.status()?.value ?: 500
                    HostMetrics.finish(trace, status, mark.elapsedNow().inWholeMicroseconds)
                    HttpLog.outbound(status, method, path, remote, mark.elapsedNow().inWholeMilliseconds)
                    return@intercept
                }

                // 请求体只在这里读一次；GET/HEAD 没有语义上的请求体，其余方法（含 WebDAV
                // 的 PROPFIND / LOCK / MKCOL）一律透传，否则插件拿不到 XML 与上传内容。
                // 小请求体留在内存随事件载荷下发；超过上限的落盘，
                // 插件经 `ctx.bodyStream()` 分块拉取，避免整包复制进事件泵。
                val storedBody = HostHttpBodies.capture(call, method)
                if (storedBody == null) {
                    HostMetrics.finish(
                        trace,
                        HttpStatusCode.PayloadTooLarge.value,
                        mark.elapsedNow().inWholeMicroseconds,
                    )
                    return@intercept
                }

                HttpLog.inbound(method, path, remote)
                if (storedBody.streaming || storedBody.length > 0) {
                    HttpLog.inboundBody(
                        remote,
                        if (storedBody.streaming) {
                            val length = storedBody.length
                            if (length >= 0) "[stream $length bytes]" else "[stream chunked]"
                        } else {
                            HostHttpSupport.snippet(storedBody.memoryBytes())
                        },
                    )
                }

                try {
                    proceed()
                } catch (e: Throwable) {
                    if (method == "GET" && path == "/api/sse") {
                        // 客户端断开 / 停机是 SSE 的正常收尾，不当成请求失败
                        Log.debug("SSE 响应结束：${e.message}", tag = "SSE")
                    } else {
                        // 对应 ErrorWebFilter：先记完整错误链，再把异常交回引擎
                        HttpLog.error(remote, "$method $path 处理失败", e, Log.site())
                        call.attributes.put(
                            HostHttpSupport.ResponseSnippetKey,
                            HostHttpSupport.snippet(
                                e.toString().substringBefore('\n').encodeToByteArray(),
                            ),
                        )
                        throw e
                    }
                } finally {
                    HostHttpBodies.release(call)
                    val status = call.response.status()?.value ?: 500
                    HostMetrics.finish(trace, status, mark.elapsedNow().inWholeMicroseconds)
                    HttpLog.outbound(status, method, path, remote, mark.elapsedNow().inWholeMilliseconds)
                    call.attributes.getOrNull(HostHttpSupport.ResponseSnippetKey)?.let {
                        HttpLog.outboundBody(status, remote, it)
                    }
                }
            }

            routing {
                get("/healthz") {
                    HostHttpSupport.respondLoggedText(call, "ok")
                }

                get("/ping") {
                    val id = pingPluginId
                    if (id == null) {
                        HostHttpSupport.respondLoggedText(
                            call,
                            "没有已启动的插件",
                            HttpStatusCode.ServiceUnavailable,
                        )
                        return@get
                    }
                    val reply = HostPump.request(id, KEEL_SUBJECT_PING.toULong(), null, 2000)
                    if (reply != null && reply.status == KEEL_OK.toInt()) {
                        HostHttpSupport.respondLoggedText(call, "ok")
                    } else {
                        HostHttpSupport.respondLoggedText(
                            call,
                            "插件未响应",
                            HttpStatusCode.GatewayTimeout,
                        )
                    }
                }

                // SSE：POST 换标识 → GET 建流 → POST /sse/registry 补绑登录用户。
                // 建流请求由浏览器原生 EventSource 发出，带不了自定义头，所以永远是匿名的。
                post("/api/sse") {
                    if (!call.request.headers[SSE_UPGRADE_HEADER].equals(SSE_UPGRADE_VALUE, ignoreCase = true)) {
                        HostHttpSupport.respondFailure(
                            call,
                            HttpStatusCode.BadRequest,
                            "缺少 $SSE_UPGRADE_HEADER: $SSE_UPGRADE_VALUE",
                        )
                        return@post
                    }
                    val id = HostSse.createId()
                    HostHttpSupport.respondLoggedText(
                        call,
                        """{"code":200,"msg":"success","data":"$id"}""",
                    )
                }

                get("/api/sse") {
                    val id = call.request.queryParameters[SSE_ID_PARAM]?.trim()
                    if (id.isNullOrEmpty()) {
                        HostHttpSupport.respondFailure(
                            call,
                            HttpStatusCode.BadRequest,
                            "缺少查询参数 $SSE_ID_PARAM",
                        )
                        return@get
                    }
                    call.respond(HostSseContent(HostSse.open(id)))
                }

                post("/api/sse/registry") {
                    val id = sseIdOf(HostHttpBodies.get(call)?.memoryBytes())
                    if (id != null) {
                        val headers = call.request.headers.entries()
                            .associate { it.key to it.value.joinToString(",") }
                        val userId = HostHttpSupport.bearerToken(headers)?.let { token ->
                            runCatching { HostAuth.authenticate(token)?.id }.getOrNull()
                        }
                        if (userId != null) HostSse.bind(id, userId)
                    }
                    HostHttpSupport.respondLoggedText(
                        call,
                        """{"code":200,"msg":"success","data":{"message":"success"}}""",
                    )
                }

                route("{...}") {
                    handle {
                        dispatch(call)
                    }
                }
            }
        }
        server.start(wait = false)
        // 等连接器真正绑定：Ktor 的「Responding at」在绑定后输出，启动完成日志要排在它之后；
        // port=0 时真实端口要等这里才能拿到
        val actualPort = try {
            val connectors = runBlocking { server.engine.resolvedConnectors() }
            connectors.firstOrNull()?.port ?: listenPort
        } catch (e: Throwable) {
            runCatching { server.stop(0, 0) }
            throw e
        }
        engine = server
        boundPort = actualPort
        Log.info("http listening on $host:$actualPort", tag = "Http")
        return actualPort
    }

    /** 先停止接收新请求，再交给插件 shutdown。 */
    fun stop() {
        runBlocking { HostSse.closeAll() }
        engine?.stop(500, 2000)
        engine = null
        boundPort = 0
    }

    /** 从 `/api/sse/registry` 的请求体里取 `sseId`；解析失败按未登记处理。 */
    private fun sseIdOf(body: ByteArray?): String? {
        if (body == null || body.isEmpty()) return null
        return runCatching {
            JsonLenient.parseToJsonElement(body.decodeToString()).jsonObject["sseId"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /** 把插件的错误信封重建成 [KeelRemoteException]；载荷缺失时给出状态码说明。 */
    private fun remoteError(pluginId: ULong, reply: HostEvent, callSite: Throwable): KeelRemoteException {
        val payload = reply.payload?.let {
            runCatching { JsonLenient.decodeFromString<KeelErrorPayload>(it.decodeToString()) }.getOrNull()
        }
        return KeelRemoteException(
            plugin = PluginNames.of(pluginId),
            chain = payload?.chain?.takeIf { it.isNotEmpty() }
                ?: listOf(KeelErrorEntry("PluginFailure", "插件返回 status=${reply.status}")),
            // 丢掉 `Throwable.<init>` 这类构造帧，只留真正调用方
            callerFrames = callSite.toKeelError().chain.firstOrNull()?.frames.orEmpty()
                .dropWhile { it.symbol.startsWith("kfun:kotlin.Throwable#<init>") },
        )
    }

    /**
     * 把插件的流式响应写进 Ktor。
     *
     * 每次拉取都是 [HostPump.request]：泵线程只负责转发与配对，等待发生在 Ktor 协程上；
     * 客户端断开时 `respondBytesWriter` 抛异常，finally 会发 CLOSE 让插件释放 Flow。
     */
    private suspend fun writeStream(
        call: ApplicationCall,
        pluginId: ULong,
        streamId: String,
        contentType: ContentType?,
        status: HttpStatusCode,
    ) {
        call.respondBytesWriter(contentType, status) {
            try {
                while (true) {
                    val reply = HostPump.request(
                        pluginId,
                        KEEL_SUBJECT_HTTP_STREAM_PULL.toULong(),
                        ServiceWire.encode(HttpStreamPull.serializer(), HttpStreamPull(streamId)),
                        STREAM_PULL_TIMEOUT_MS,
                    )
                    if (reply == null || reply.status != KEEL_OK.toInt()) break
                    val chunk = runCatching {
                        HttpStreamWire.decode(reply.payload ?: ByteArray(0))
                    }.getOrNull() ?: break
                    if (chunk.bytes.isNotEmpty()) writeFully(chunk.bytes)
                    if (chunk.eof) break
                }
            } finally {
                // 客户端断开时当前协程已取消；CLOSE 必须送出去，插件才能释放 Flow
                withContext(NonCancellable) {
                    runCatching {
                        HostPump.request(
                            pluginId,
                            KEEL_SUBJECT_HTTP_STREAM_CLOSE.toULong(),
                            ServiceWire.encode(HttpStreamPull.serializer(), HttpStreamPull(streamId)),
                            1000,
                        )
                    }
                }
            }
        }
    }

    /**
     * 兜底分发：`/` 跳转 → 插件路由 → 站点 -> 404。
     *
     * Ktor 内建的 `/healthz`、`/ping`、`/api/sse*` 已在前面的路由里注册，优先级最高；
     * 这里只处理它们之外的请求。站点不参与任何全局兜底：没有挂载命中就是 404。
     */
    private suspend fun dispatch(call: ApplicationCall) {
        val path = call.request.path()
        val method = call.request.httpMethod.value

        // `/` 只做 302：目标由 server.root-redirect 或插件 rootRedirect 决定
        if (path == "/") {
            if (method.equals(HttpMethod.Get.value, true) || method.equals(HttpMethod.Head.value, true)) {
                val target = HostSites.rootRedirect()
                if (target == null) {
                    HostHttpSupport.respondLoggedText(call, "not found", HttpStatusCode.NotFound)
                } else {
                    call.response.headers.append(HttpHeaders.Location, target, safeOnly = false)
                    call.respond(HttpStatusCode.Found)
                }
            } else {
                HostHttpSupport.respondLoggedText(call, "not found", HttpStatusCode.NotFound)
            }
            return
        }

        // `/res/` 是资源保留命名空间：插件路由（包括根级通配）不得吞掉它
        val reservedResourcePath = path == "/res" || path.startsWith("/res/")
        // 升级请求只匹配 WebSocket 路由，普通请求反之；两类路由互不串味
        val upgrade = isWebSocketUpgrade(call)
        val match = if (reservedResourcePath) null else HostRoutes.match(method, path, websocket = upgrade)
        if (match != null) {
            call.attributes.getOrNull(HostRequestTraceKey)?.route(
                pluginId = match.pluginId,
                routeId = match.routeId,
                method = match.method,
                path = match.path,
            )
            handleRoute(call, match)
            return
        }

        // 站点只接受 GET / HEAD；其余方法继续按未命中处理
        if (method.equals(HttpMethod.Get.value, true) || method.equals(HttpMethod.Head.value, true)) {
            val site = HostSites.match(path)
            if (site != null) {
                HostSitesHttp.handle(call, site)
                return
            }
        }
        HostHttpSupport.respondLoggedText(call, "not found", HttpStatusCode.NotFound)
    }

    /** 是否是 WebSocket 升级请求；只有 GET 且带 `Upgrade: websocket` 才算。 */
    private fun isWebSocketUpgrade(call: ApplicationCall): Boolean =
        call.request.httpMethod == HttpMethod.Get &&
            call.request.headers[HttpHeaders.Upgrade]?.equals("websocket", ignoreCase = true) == true

    private suspend fun handleRoute(call: ApplicationCall, match: RouteMatch) {
        // 这一层是 suspend，影子栈看不到；用调用点标注一帧，调试器才能把「谁在等插件」拼全
        val trace = intArrayOf(Debug.bridgeId(Log.site()))
        val remote = remoteInfoOf(call)
        val path = call.request.path()
        val method = call.request.httpMethod.value
        val requestTrace = call.attributes.getOrNull(HostRequestTraceKey)

        // 请求体已在 Monitoring 阶段读过，这里直接复用，避免二次读流
        val storedBody = HostHttpBodies.get(call)
            ?: HostRequestBodies.memory(ByteArray(0))
        val request = HttpRequest(
            method = method,
            path = path,
            query = call.request.queryParameters.entries().associate { it.key to it.value },
            headers = call.request.headers.entries().associate { it.key to it.value.joinToString(",") },
            body = storedBody.memoryBytes(),
            streaming = storedBody.streaming,
            bodyStreamId = storedBody.id,
            bodyLength = storedBody.length,
            remoteAddress = requestTrace?.clientIp,
            traceId = requestTrace?.traceId,
        )

        // 带 @Permission 但没装授权实现：fail closed，不能因为「看起来是公开路由」就放行
        if (match.permissions.isNotEmpty() && !HostAuth.hasAuthorizer()) {
            Log.warn(
                "$method $path 需要权限 ${match.permissions.joinToString()}，但未安装授权实现",
                tag = "Auth",
            )
            HostHttpSupport.respondFailure(call, HttpStatusCode.ServiceUnavailable, "服务未安装授权实现")
            return
        }

        val token = HostHttpSupport.bearerToken(request.headers)
        val authenticated = if (token == null) {
            null
        } else {
            try {
                HostAuth.authenticate(token)
            } catch (e: AuthUnavailableException) {
                Log.warn("$method $path 认证失败：${e.message}", tag = "Auth")
                HostHttpSupport.respondFailure(call, HttpStatusCode.ServiceUnavailable, e.message ?: "认证服务不可用")
                return
            }
        }

        // 把授权规则并进请求快照，插件的 ctx.hasPermission 才能本地判定
        val user = if (authenticated == null) {
            null
        } else {
            try {
                HostAuth.enrich(authenticated)
            } catch (e: AuthUnavailableException) {
                // 只有需要权限判定的路由必须拒绝；其余路由按未富化快照执行
                if (match.permissions.isNotEmpty()) {
                    Log.warn("$method $path 授权快照不可用：${e.message}", tag = "Auth")
                    HostHttpSupport.respondFailure(call, HttpStatusCode.ServiceUnavailable, e.message ?: "授权服务不可用")
                    return
                }
                Log.warn("$method $path 授权快照不可用，按空规则继续：${e.message}", tag = "Auth")
                authenticated
            }
        }

        // 白名单只免「没登录就 401」，不免权限
        val needsLogin = path.startsWith("/api/") && !HostAuth.isWhitelisted(path)
        if (needsLogin && user == null) {
            HostHttpSupport.respondFailure(call, HttpStatusCode.Unauthorized, "身份认证失败，请重新登录")
            return
        }

        if (match.permissions.isNotEmpty()) {
            val userId = user?.id ?: run {
                HostHttpSupport.respondFailure(call, HttpStatusCode.Unauthorized, "身份认证失败，请重新登录")
                return
            }
            val granted = try {
                HostAuth.authorize(userId, match.permissions)
            } catch (e: AuthUnavailableException) {
                Log.warn("$method $path 授权失败：${e.message}", tag = "Auth")
                HostHttpSupport.respondFailure(call, HttpStatusCode.ServiceUnavailable, e.message ?: "授权服务不可用")
                return
            }
            if (!granted) {
                HostHttpSupport.respondFailure(call, HttpStatusCode.Forbidden, "没有权限访问该资源")
                return
            }
        }

        // P1 preRoute：鉴权之后、插件 handler 之前；脚本只能更严格，不能绕过 Host 的认证
        val preRoute = MiddlewarePipeline.preRoute(
            middlewareRequest(
                phase = MiddlewarePhase.PRE_ROUTE,
                call = call,
                trace = requestTrace,
                userId = user?.id,
                pluginId = match.pluginId,
                routeId = match.routeId,
            ),
        )
        if (preRoute is MiddlewareResult.Respond || preRoute is MiddlewareResult.Reject) {
            respondMiddleware(call, preRoute)
            return
        }

        // WebSocket：鉴权与普通路由一致，握手后会话交给 HostWebSockets 双向转发
        if (match.websocket) {
            HostWebSockets.handle(call, match, request, user)
            return
        }

        // release 构建（K/N 2.4.20）里，协程恢复后再去取 `Json` 伴生对象会得到 null
        // （StringJsonLexer 构造时解空指针）。在挂起前抓一份实例，恢复后只用这个局部值。
        val json = Json

        val payload = json.encodeToString(
            HttpRouteRequest.serializer(),
            HttpRouteRequest(
                routeId = match.routeId,
                pathParameters = match.pathParameters,
                request = request,
                user = user,
            ),
        ).encodeToByteArray()

        // 进消息泵之前先留一份调用方栈：出错时要能看到「谁发起的」，
        // 而不是泵唤醒后调度器留下的那一串无意义帧
        val callSite = Throwable()

        // 准入：每插件在途上限。超过后立刻 503，不再读更多请求，也不把压力堆进插件。
        if (!HostPump.tryAdmit(match.pluginId)) {
            HostHttpSupport.respondFailure(
                call,
                HttpStatusCode.ServiceUnavailable,
                "插件 ${PluginNames.of(match.pluginId)} 在途请求已达上限",
            )
            return
        }

        // 在途请求体：插件要等上传完成才可能应答，用更长的等待上限
        val timeout = if (storedBody.streaming) STREAMING_REQUEST_TIMEOUT_MS else REQUEST_TIMEOUT_MS
        val reply = try {
            HostPump.request(
                match.pluginId,
                KEEL_SUBJECT_HTTP.toULong(),
                payload,
                timeout,
                trace,
            )
        } finally {
            HostPump.releaseAdmission(match.pluginId)
        }
        if (reply != null && reply.status != KEEL_OK.toInt()) {
            val error = remoteError(match.pluginId, reply, callSite)
            // 自己记录并返回 JSON，不再把异常抛给 Ktor（避免它再打一遍 Unhandled）
            HttpLog.error(remote, "$method $path 处理失败", error, Log.site())
            call.respondText(
                text = HostHttpSupport.errorBody(500, error.chain.firstOrNull()?.message ?: "插件执行失败"),
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.InternalServerError,
            )
            return
        }
        val response = reply?.payload?.let {
            try {
                json.decodeFromString(HttpRouteResponse.serializer(), it.decodeToString())
            } catch (e: Throwable) {
                Log.warn("插件响应无法解码：${e.message}", tag = "Http")
                null
            }
        }
        if (response == null) {
            HostHttpSupport.respondLoggedText(call, "插件无响应", HttpStatusCode.GatewayTimeout)
            return
        }

        // 出站日志要打印的响应体（截断）；流式响应只标记存在
        call.attributes.put(
            HostHttpSupport.ResponseSnippetKey,
            if (response.streamId != null) "[stream]" else HostHttpSupport.snippet(response.body),
        )

        val status = HttpStatusCode.fromValue(response.status)

        // P1 egress：插件响应写回之前；只允许改状态码与响应头，不能改 body
        val egress = MiddlewarePipeline.egress(
            middlewareRequest(
                phase = MiddlewarePhase.EGRESS,
                call = call,
                trace = requestTrace,
                status = status.value,
                userId = user?.id,
                pluginId = match.pluginId,
                routeId = match.routeId,
            ),
        )
        // 中间件头优先于插件头：同名时插件那一份直接丢弃，避免重复头
        val egressNames = egress.headers.keys.map { it.lowercase() }.toSet()
        egress.headers.forEach { (name, value) ->
            if (!name.equals(HttpHeaders.ContentType, ignoreCase = true) &&
                !name.equals(HttpHeaders.ContentLength, ignoreCase = true)
            ) {
                call.response.headers.append(name, value, safeOnly = false)
            }
        }
        val finalStatus = egress.status?.let { HttpStatusCode.fromValue(it) } ?: status

        // 插件给的自定义头（WebDAV 的 DAV / Allow / ETag / Content-Range 等）；
        // Content-Type / Content-Length 由 respondBytes 统一写，不接受插件覆盖
        response.headers.forEach { (name, value) ->
            if (!name.equals(HttpHeaders.ContentType, ignoreCase = true) &&
                !name.equals(HttpHeaders.ContentLength, ignoreCase = true) &&
                !egressNames.contains(name.lowercase())
            ) {
                call.response.headers.append(name, value, safeOnly = false)
            }
        }

        val contentType = runCatching { ContentType.parse(response.contentType) }.getOrNull()
        val streamId = response.streamId
        if (streamId != null && !method.equals(HttpMethod.Head.value, ignoreCase = true)) {
            writeStream(call, match.pluginId, streamId, contentType, finalStatus)
            return
        }
        if (streamId != null) {
            // HEAD 不写 body，但插件已经登记了流；显式关闭，避免 Flow 挂在插件里
            runCatching {
                HostPump.request(
                    match.pluginId,
                    KEEL_SUBJECT_HTTP_STREAM_CLOSE.toULong(),
                    ServiceWire.encode(HttpStreamPull.serializer(), HttpStreamPull(streamId)),
                    1000,
                )
            }
        }
        if (method.equals(HttpMethod.Head.value, ignoreCase = true)) {
            // HEAD 只回首部：插件可以给 Content-Length（不必把整个文件读进内存），
            // 没给时退回 body 的长度
            val length = response.headers.entries
                .firstOrNull { it.key.equals(HttpHeaders.ContentLength, ignoreCase = true) }
                ?.value
                ?: response.body.size.toString()
            call.response.headers.append(HttpHeaders.ContentLength, length, safeOnly = false)
            call.respondBytes(ByteArray(0), contentType, finalStatus)
        } else {
            call.respondBytes(response.body, contentType, finalStatus)
        }
    }

    /** 构造中间件请求快照；query / headers 仍取自当前 [call]，body 不传给中间件。 */
    private fun middlewareRequest(
        phase: MiddlewarePhase,
        call: ApplicationCall,
        trace: HostRequestTrace?,
        status: Int? = null,
        userId: String? = null,
        pluginId: ULong? = null,
        routeId: String? = null,
    ): MiddlewareRequest = MiddlewareRequest(
        phase = phase,
        method = call.request.httpMethod.value,
        path = call.request.path(),
        query = call.request.queryParameters.entries().associate { it.key to it.value },
        headers = call.request.headers.entries().associate { it.key to it.value.joinToString(",") },
        clientIp = trace?.clientIp ?: clientIpOf(call),
        host = call.request.headers[HttpHeaders.Host].orEmpty(),
        traceId = trace?.traceId.orEmpty(),
        userId = userId,
        pluginId = pluginId,
        routeId = routeId,
        status = status,
    )

    /** 中间件短路：Respond 直接写响应，Reject 走统一错误信封。 */
    private suspend fun respondMiddleware(call: ApplicationCall, result: MiddlewareResult) {
        when (result) {
            is MiddlewareResult.Respond -> {
                val status = result.status?.let { HttpStatusCode.fromValue(it) } ?: HttpStatusCode.OK
                result.headers.forEach { (name, value) ->
                    call.response.headers.append(name, value, safeOnly = false)
                }
                val contentType = runCatching { ContentType.parse(result.contentType) }.getOrNull()
                call.attributes.put(
                    HostHttpSupport.ResponseSnippetKey,
                    HostHttpSupport.snippet(result.body),
                )
                call.respondBytes(result.body, contentType, status)
            }

            is MiddlewareResult.Reject -> HostHttpSupport.respondFailure(
                call,
                HttpStatusCode.fromValue(result.status),
                result.message,
            )

            MiddlewareResult.Continue -> Unit

            is MiddlewareResult.Patch -> Unit
        }
    }

}
