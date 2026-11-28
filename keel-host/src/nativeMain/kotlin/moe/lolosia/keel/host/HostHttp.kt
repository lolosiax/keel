package moe.lolosia.keel.host

import io.ktor.http.ContentRange
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentRangeHeaderValue
import io.ktor.http.defaultForFilePath
import io.ktor.http.fromHttpToGmtDate
import io.ktor.http.parseRangesSpecifier
import io.ktor.http.RangeUnits
import io.ktor.http.toHttpDate
import io.ktor.util.date.GMTDate
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.*
import io.ktor.server.request.*
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.AttributeKey
import io.ktor.utils.io.*
import kotlinx.io.readByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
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
import moe.lolosia.keel.api.res.ResourceAuth
import moe.lolosia.keel.api.web.HttpStreamPull
import moe.lolosia.keel.api.web.HttpStreamWire
import moe.lolosia.keel.host.auth.*
import moe.lolosia.keel.host.plugin.HostEvent
import moe.lolosia.keel.host.plugin.HostPump
import moe.lolosia.keel.host.plugin.HostRequestBodies
import moe.lolosia.keel.host.plugin.PluginNames
import moe.lolosia.keel.host.plugin.StoredRequestBody
import moe.lolosia.keel.host.res.HostResources
import moe.lolosia.keel.host.res.ResourceMatch
import moe.lolosia.keel.host.route.HostRoutes
import moe.lolosia.keel.host.sse.HostSse
import moe.lolosia.keel.host.sse.HostSseContent

/**
 * Host 独占的 HTTP 入口。
 *
 * - `/healthz`：Host 自身存活；
 * - `/ping`：经事件泵向插件发 PING 并等 COMPLETE；
 * - 其余路径：按已注册的路由表分发到插件，载荷是 `HttpRouteRequest` 快照。
 *
 * 请求进入插件时，handler 用 `HostPump.request` 挂起（`suspendCancellableCoroutine`
 * 的等价语义），由泵线程投递并 resume；`ApplicationCall` / `Continuation` 不跨 ABI。
 */
internal object HostHttp {

    /** 请求体在 Monitoring 阶段读一次，后续分发直接复用（避免二次读流）。 */
    private val RequestBodyKey = AttributeKey<StoredRequestBody>("keel.http.requestBody")

    /** 小请求体直接随事件载荷下发；超过后落盘，插件按块拉取。 */
    private const val SMALL_BODY_LIMIT = 64 * 1024

    /** 单次请求体硬上限：1 GiB。 */
    private const val MAX_BODY_BYTES = 1024L * 1024 * 1024

    /** 流式响应单次拉取的最长等待；插件空闲时回 `pending`，Host 继续拉。 */
    private const val STREAM_PULL_TIMEOUT_MS = 30_000L

    /** 出站日志要打印的响应片段，由具体 handler 在响应前写入。 */
    private val ResponseSnippetKey = AttributeKey<String>("keel.http.responseSnippet")

    private const val BODY_LIMIT = 200

    /** SSE 握手：`POST /api/sse` 必须带 `x-upgrade: event-source`。 */
    private const val SSE_UPGRADE_HEADER = "x-upgrade"
    private const val SSE_UPGRADE_VALUE = "event-source"

    /** 建流请求的查询参数名。 */
    private const val SSE_ID_PARAM = "eventSourceId"

    /** 插件可能比 Host 新：多出来的错误信封字段直接忽略，不要解不出来。 */
    private val JsonLenient = Json { ignoreUnknownKeys = true }

    private fun snippet(bytes: ByteArray): String {
        val text = bytes.decodeToString()
        return if (text.length <= BODY_LIMIT) text else
            text.take(BODY_LIMIT) + "...(${text.length - BODY_LIMIT} more)"
    }

    private suspend fun ApplicationCall.respondLoggedText(
        text: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ) {
        attributes.put(ResponseSnippetKey, snippet(text.encodeToByteArray()))
        respondText(text, status = status)
    }

    private var engine: EmbeddedServer<*, *>? = null

    /** 启动并立即返回；重复调用无副作用。 */
    fun start(port: Int, pingPluginId: ULong?) {
        if (engine != null) return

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
                        host = "0.0.0.0"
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

            // 入站 / 出站日志：模块列固定 HTTP IN / HTTP OUT [status]，来源列是客户端地址
            intercept(ApplicationCallPipeline.Monitoring) {
                val mark = TimeSource.Monotonic.markNow()
                val remote = remoteInfoOf(call)
                val method = call.request.httpMethod.value
                val path = call.request.path()

                // 请求体只在这里读一次；GET/HEAD 没有语义上的请求体，其余方法（含 WebDAV
                // 的 PROPFIND / LOCK / MKCOL）一律透传，否则插件拿不到 XML 与上传内容。
                // 小请求体留在内存随事件载荷下发；超过 [SMALL_BODY_LIMIT] 的落盘，
                // 插件经 `ctx.bodyStream()` 分块拉取，避免整包复制进事件泵。
                val storedBody = try {
                    call.readRequestBody(method)
                } catch (_: BodyTooLarge) {
                    val body = errorBody(413, "请求体超过上限")
                    call.attributes.put(ResponseSnippetKey, snippet(body.encodeToByteArray()))
                    call.respondText(body, ContentType.Application.Json, HttpStatusCode.PayloadTooLarge)
                    return@intercept
                }
                call.attributes.put(RequestBodyKey, storedBody)

                HttpLog.inbound(method, path, remote)
                if (storedBody.length > 0) {
                    HttpLog.inboundBody(
                        remote,
                        if (storedBody.streaming) "[stream ${storedBody.length} bytes]"
                        else snippet(storedBody.memoryBytes()),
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
                            ResponseSnippetKey,
                            snippet(e.toString().substringBefore('\n').encodeToByteArray()),
                        )
                        throw e
                    }
                } finally {
                    call.attributes.getOrNull(RequestBodyKey)?.let { HostRequestBodies.release(it) }
                    val status = call.response.status()?.value ?: 500
                    HttpLog.outbound(status, method, path, remote, mark.elapsedNow().inWholeMilliseconds)
                    call.attributes.getOrNull(ResponseSnippetKey)?.let {
                        HttpLog.outboundBody(status, remote, it)
                    }
                }
            }

            routing {
                get("/healthz") {
                    call.respondLoggedText("ok")
                }

                get("/ping") {
                    val id = pingPluginId
                    if (id == null) {
                        call.respondLoggedText("没有已启动的插件", HttpStatusCode.ServiceUnavailable)
                        return@get
                    }
                    val reply = HostPump.request(id, KEEL_SUBJECT_PING.toULong(), null, 2000)
                    if (reply != null && reply.status == KEEL_OK.toInt()) {
                        call.respondLoggedText("ok")
                    } else {
                        call.respondLoggedText("插件未响应", HttpStatusCode.GatewayTimeout)
                    }
                }

                // SSE：POST 换标识 → GET 建流 → POST /sse/registry 补绑登录用户。
                // 建流请求由浏览器原生 EventSource 发出，带不了自定义头，所以永远是匿名的。
                post("/api/sse") {
                    if (!call.request.headers[SSE_UPGRADE_HEADER].equals(SSE_UPGRADE_VALUE, ignoreCase = true)) {
                        call.respondFailure(HttpStatusCode.BadRequest, "缺少 $SSE_UPGRADE_HEADER: $SSE_UPGRADE_VALUE")
                        return@post
                    }
                    val id = HostSse.createId()
                    call.respondLoggedText("""{"code":200,"msg":"success","data":"$id"}""")
                }

                get("/api/sse") {
                    val id = call.request.queryParameters[SSE_ID_PARAM]?.trim()
                    if (id.isNullOrEmpty()) {
                        call.respondFailure(HttpStatusCode.BadRequest, "缺少查询参数 $SSE_ID_PARAM")
                        return@get
                    }
                    call.respond(HostSseContent(HostSse.open(id)))
                }

                post("/api/sse/registry") {
                    val id = sseIdOf(call.attributes.getOrNull(RequestBodyKey)?.memoryBytes())
                    if (id != null) {
                        val headers = call.request.headers.entries()
                            .associate { it.key to it.value.joinToString(",") }
                        val userId = bearerToken(headers)?.let { token ->
                            runCatching { HostAuth.authenticate(token)?.id }.getOrNull()
                        }
                        if (userId != null) HostSse.bind(id, userId)
                    }
                    call.respondLoggedText("""{"code":200,"msg":"success","data":{"message":"success"}}""")
                }

                // Host 独占的资源出口：鉴权、Range、ETag、Content-Type 都在这里统一处理
                route("/res/{...}") {
                    get { handleResource(call) }
                    head { handleResource(call) }
                }

                route("{...}") {
                    handle {
                        dispatch(call)
                    }
                }
            }
        }
        server.start(wait = false)
        // 等连接器真正绑定：Ktor 的「Responding at」在绑定后输出，启动完成日志要排在它之后
        runBlocking { server.engine.resolvedConnectors() }
        engine = server
        Log.info("http listening on 0.0.0.0:$port", tag = "Http")
    }

    /** 先停止接收新请求，再交给插件 shutdown。 */
    fun stop() {
        runBlocking { HostSse.closeAll() }
        engine?.stop(500, 2000)
        engine = null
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

    /** 与前端约定的错误体：`{ "data": null, "code": <status>, "msg": "..." }`。 */
    private fun errorBody(code: Int, message: String): String =
        """{"data":null,"code":$code,"msg":${jsonString(message)}}"""

    /** 认证 / 授权失败：直接回 JSON 信封，不再进插件。 */
    private suspend fun ApplicationCall.respondFailure(status: HttpStatusCode, message: String) {
        val body = errorBody(status.value, message)
        attributes.put(ResponseSnippetKey, snippet(body.encodeToByteArray()))
        respondText(body, ContentType.Application.Json, status)
    }

    /** 取 `Authorization: Bearer <token>`；头名大小写不敏感。 */
    private fun bearerToken(headers: Map<String, String>): String? =
        headers.entries
            .firstOrNull { it.key.equals("Authorization", ignoreCase = true) }
            ?.value
            ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substring(7)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun jsonString(text: String): String = buildString {
        append('"')
        for (ch in text) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }

    /** 请求体超过硬上限；在 Monitoring 阶段直接回 413。 */
    private class BodyTooLarge : Exception()

    /**
     * 读一次请求体：小请求体进内存，大请求体落盘。
     *
     * 必须按字节读：WebDAV 的 PUT 是二进制，`receiveText()` 会按 UTF-8 解码把内容弄坏。
     * 走 `receiveChannel()` 而不是 `receive<ByteArray>()`：后者在空 body 的 OPTIONS
     * 上会让 Ktor 的转换器解空指针（release 构建直接 ACCESS_VIOLATION）。
     */
    private suspend fun ApplicationCall.readRequestBody(method: String): StoredRequestBody {
        if (method.equals("GET", ignoreCase = true) || method.equals("HEAD", ignoreCase = true)) {
            return HostRequestBodies.memory(ByteArray(0))
        }
        val contentLength = request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: -1
        if (contentLength > MAX_BODY_BYTES) throw BodyTooLarge()
        if (contentLength == 0L) return HostRequestBodies.memory(ByteArray(0))

        val channel = receiveChannel()
        if (contentLength in 1L..SMALL_BODY_LIMIT.toLong()) {
            return HostRequestBodies.memory(channel.readRemaining(contentLength).readByteArray())
        }

        val spool = HostRequestBodies.openSpool()
        try {
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read <= 0) break
                total += read
                if (total > MAX_BODY_BYTES) throw BodyTooLarge()
                spool.append(buffer, read)
            }
            return spool.finish()
        } catch (t: Throwable) {
            spool.abort()
            throw t
        }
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

    private suspend fun dispatch(call: ApplicationCall) {
        // 这一层是 suspend，影子栈看不到；用调用点标注一帧，调试器才能把「谁在等插件」拼全
        val trace = intArrayOf(Debug.bridgeId(Log.site()))
        val remote = remoteInfoOf(call)
        val path = call.request.path()
        val method = call.request.httpMethod.value
        val match = HostRoutes.match(method, path)
        if (match == null) {
            call.respondLoggedText("not found", HttpStatusCode.NotFound)
            return
        }

        // 请求体已在 Monitoring 阶段读过，这里直接复用，避免二次读流
        val storedBody = call.attributes.getOrNull(RequestBodyKey)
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
        )

        // 带 @Permission 但没装授权实现：fail closed，不能因为「看起来是公开路由」就放行
        if (match.permissions.isNotEmpty() && !HostAuth.hasAuthorizer()) {
            Log.warn(
                "$method $path 需要权限 ${match.permissions.joinToString()}，但未安装授权实现",
                tag = "Auth",
            )
            call.respondFailure(HttpStatusCode.ServiceUnavailable, "服务未安装授权实现")
            return
        }

        val token = bearerToken(request.headers)
        val authenticated = if (token == null) {
            null
        } else {
            try {
                HostAuth.authenticate(token)
            } catch (e: AuthUnavailableException) {
                Log.warn("$method $path 认证失败：${e.message}", tag = "Auth")
                call.respondFailure(HttpStatusCode.ServiceUnavailable, e.message ?: "认证服务不可用")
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
                    call.respondFailure(HttpStatusCode.ServiceUnavailable, e.message ?: "授权服务不可用")
                    return
                }
                Log.warn("$method $path 授权快照不可用，按空规则继续：${e.message}", tag = "Auth")
                authenticated
            }
        }

        // 白名单只免「没登录就 401」，不免权限
        val needsLogin = path.startsWith("/api/") && !HostAuth.isWhitelisted(path)
        if (needsLogin && user == null) {
            call.respondFailure(HttpStatusCode.Unauthorized, "身份认证失败，请重新登录")
            return
        }

        if (match.permissions.isNotEmpty()) {
            val userId = user?.id ?: run {
                call.respondFailure(HttpStatusCode.Unauthorized, "身份认证失败，请重新登录")
                return
            }
            val granted = try {
                HostAuth.authorize(userId, match.permissions)
            } catch (e: AuthUnavailableException) {
                Log.warn("$method $path 授权失败：${e.message}", tag = "Auth")
                call.respondFailure(HttpStatusCode.ServiceUnavailable, e.message ?: "授权服务不可用")
                return
            }
            if (!granted) {
                call.respondFailure(HttpStatusCode.Forbidden, "没有权限访问该资源")
                return
            }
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
            call.respondFailure(
                HttpStatusCode.ServiceUnavailable,
                "插件 ${PluginNames.of(match.pluginId)} 在途请求已达上限",
            )
            return
        }

        val reply = try {
            HostPump.request(
                match.pluginId,
                KEEL_SUBJECT_HTTP.toULong(),
                payload,
                30_000,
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
                text = errorBody(500, error.chain.firstOrNull()?.message ?: "插件执行失败"),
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
            call.respondLoggedText("插件无响应", HttpStatusCode.GatewayTimeout)
            return
        }

        // 出站日志要打印的响应体（截断）；流式响应只标记存在
        call.attributes.put(
            ResponseSnippetKey,
            if (response.streamId != null) "[stream]" else snippet(response.body),
        )

        // 插件给的自定义头（WebDAV 的 DAV / Allow / ETag / Content-Range 等）；
        // Content-Type / Content-Length 由 respondBytes 统一写，不接受插件覆盖
        response.headers.forEach { (name, value) ->
            if (!name.equals(HttpHeaders.ContentType, ignoreCase = true) &&
                !name.equals(HttpHeaders.ContentLength, ignoreCase = true)
            ) {
                call.response.headers.append(name, value, safeOnly = false)
            }
        }

        val status = HttpStatusCode.fromValue(response.status)
        val contentType = runCatching { ContentType.parse(response.contentType) }.getOrNull()
        val streamId = response.streamId
        if (streamId != null && !method.equals(HttpMethod.Head.value, ignoreCase = true)) {
            writeStream(call, match.pluginId, streamId, contentType, status)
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
            call.respondBytes(ByteArray(0), contentType, status)
        } else {
            call.respondBytes(response.body, contentType, status)
        }
    }

    /**
     * `/res/` 的统一出口：鉴权、条件请求、单段 Range、Content-Type 与流式写出。
     *
     * 插件 / 声明式 resolver 只提供元数据与内容流；所有 HTTP 语义都在这里完成，
     * 避免每个插件各写一套不一致的实现。
     */
    private suspend fun handleResource(call: ApplicationCall) {
        val method = call.request.httpMethod.value
        val path = call.request.path()
        val match = HostResources.match(path)
        if (match == null) {
            call.respondLoggedText("not found", HttpStatusCode.NotFound)
            return
        }

        // 鉴权：默认 required，公开挂载必须在策略里显式写 none
        val policy = match.policy
        if (policy.auth == ResourceAuth.Required) {
            val headers = call.request.headers.entries()
                .associate { it.key to it.value.joinToString(",") }
            val token = bearerToken(headers)
            val user = if (token == null) {
                null
            } else {
                try {
                    HostAuth.authenticate(token)
                } catch (e: AuthUnavailableException) {
                    Log.warn("$method $path 认证失败：${e.message}", tag = "Auth")
                    call.respondFailure(HttpStatusCode.ServiceUnavailable, e.message ?: "认证服务不可用")
                    return
                }
            }
            if (user == null) {
                call.respondFailure(HttpStatusCode.Unauthorized, "身份认证失败，请重新登录")
                return
            }

            val permission = policy.permission
            if (permission != null) {
                if (!HostAuth.hasAuthorizer()) {
                    call.respondFailure(HttpStatusCode.ServiceUnavailable, "服务未安装授权实现")
                    return
                }
                val granted = try {
                    HostAuth.authorize(user.id, listOf(permission))
                } catch (e: AuthUnavailableException) {
                    Log.warn("$method $path 授权失败：${e.message}", tag = "Auth")
                    call.respondFailure(HttpStatusCode.ServiceUnavailable, e.message ?: "授权服务不可用")
                    return
                }
                if (!granted) {
                    call.respondFailure(HttpStatusCode.Forbidden, "没有权限访问该资源")
                    return
                }
            }
        }

        val resource = try {
            match.resolver.resolve(match.name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.warn("$method $path 资源解析失败：${e.message}", tag = "Res")
            call.respondFailure(HttpStatusCode.InternalServerError, "资源解析失败")
            return
        }
        if (resource == null) {
            call.respondLoggedText("not found", HttpStatusCode.NotFound)
            return
        }

        val size = resource.size
        val lastModified = resource.lastModified
        val etag = (resource.etag ?: if (size != null && lastModified != null) {
            """W/"$size-$lastModified""""
        } else {
            null
        })?.takeIf { value -> value.none { it == '\r' || it == '\n' } }

        etag?.let { call.response.headers.append(HttpHeaders.ETag, it, safeOnly = false) }
        lastModified?.let {
            call.response.headers.append(
                HttpHeaders.LastModified,
                GMTDate(it).toHttpDate(),
                safeOnly = false,
            )
        }
        if (policy.cacheControl.isNotBlank()) {
            call.response.headers.append(
                HttpHeaders.CacheControl,
                policy.cacheControl,
                safeOnly = false,
            )
        }
        if (resource.seekable && size != null) {
            call.response.headers.append(HttpHeaders.AcceptRanges, "bytes", safeOnly = false)
        }

        // 条件请求：If-None-Match 优先于 If-Modified-Since
        val ifNoneMatch = call.request.headers[HttpHeaders.IfNoneMatch]
        if (etagMatches(ifNoneMatch, etag)) {
            call.attributes.put(ResponseSnippetKey, "[res ${match.name} 304]")
            call.respond(HttpStatusCode.NotModified)
            return
        }
        if (ifNoneMatch == null && lastModified != null) {
            val since = call.request.headers[HttpHeaders.IfModifiedSince]
            val sinceMs = since?.let {
                runCatching { it.fromHttpToGmtDate().timestamp }.getOrNull()
            }
            if (sinceMs != null && lastModified / 1000 <= sinceMs / 1000) {
                call.attributes.put(ResponseSnippetKey, "[res ${match.name} 304]")
                call.respond(HttpStatusCode.NotModified)
                return
            }
        }

        // 单段 Range；资源不可 seek 或长度未知时按 RFC 忽略 Range，返回 200 全量
        var start = 0L
        var endExclusive: Long? = size
        var partial = false
        val rangeHeader = call.request.headers[HttpHeaders.Range]
        if (rangeHeader != null && resource.seekable && size != null && size > 0) {
            val spec = parseRangesSpecifier(rangeHeader)
            if (spec != null && spec.ranges.size == 1) {
                val range = resolveRange(spec.ranges.single(), size)
                if (range == null) {
                    call.response.headers.append(
                        HttpHeaders.ContentRange,
                        "bytes */$size",
                        safeOnly = false,
                    )
                    call.attributes.put(ResponseSnippetKey, "[res ${match.name} 416]")
                    call.respondFailure(
                        HttpStatusCode.RequestedRangeNotSatisfiable,
                        "请求的 Range 超出资源范围",
                    )
                    return
                }
                start = range.first
                endExclusive = range.last + 1
                partial = true
            }
        }

        val length = endExclusive?.let { it - start }
        val status = if (partial) HttpStatusCode.PartialContent else HttpStatusCode.OK
        val contentType = resource.contentType
            ?.let { runCatching { ContentType.parse(it) }.getOrNull() }
            ?: ContentType.defaultForFilePath(match.name)

        if (partial) {
            call.response.headers.append(
                HttpHeaders.ContentRange,
                contentRangeHeaderValue(
                    range = start until endExclusive!!,
                    fullLength = size,
                    unit = RangeUnits.Bytes,
                ),
                safeOnly = false,
            )
        }
        val rangeText = if (partial) " range=$start-${endExclusive!! - 1}" else ""
        call.attributes.put(
            ResponseSnippetKey,
            "[res ${match.name} size=${size ?: "?"}$rangeText]",
        )

        if (method.equals(HttpMethod.Head.value, ignoreCase = true)) {
            // 用 writer 写空内容：contentLength 由 Ktor 统一写一次头，
            // 避免再手工 append 后与 respondBytes 的 0 长度头冲突。
            call.respondBytesWriter(contentType, status, length) { }
            return
        }

        try {
            call.respondBytesWriter(contentType, status, length) {
                resource.open(start, length).collect { chunk ->
                    if (chunk.isNotEmpty()) writeFully(chunk)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.warn("$method $path 资源写出失败：${e.message}", tag = "Res")
            throw e
        }
    }

    private fun resolveRange(range: ContentRange, size: Long): LongRange? = when (range) {
        is ContentRange.Bounded -> {
            if (range.from >= size) {
                null
            } else {
                val end = minOf(range.to, size - 1)
                if (end < range.from) null else range.from..end
            }
        }

        is ContentRange.TailFrom -> {
            if (range.from >= size) null else range.from..(size - 1)
        }

        is ContentRange.Suffix -> {
            if (range.lastCount <= 0) null
            else maxOf(0L, size - range.lastCount)..(size - 1)
        }
    }

    private fun etagMatches(header: String?, etag: String?): Boolean {
        if (header == null || etag == null) return false
        if (header.trim() == "*") return true
        val target = normalizeEtag(etag)
        return header.split(',').any { normalizeEtag(it.trim()) == target }
    }

    private fun normalizeEtag(value: String): String =
        value.trim().removePrefix("W/").trim().trim('"')
}
