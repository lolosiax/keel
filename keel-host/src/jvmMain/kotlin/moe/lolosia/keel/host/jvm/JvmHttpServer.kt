package moe.lolosia.keel.host.jvm

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.writeFully
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import moe.lolosia.keel.api.web.HttpRequest
import moe.lolosia.keel.api.web.RouteDescriptor
import moe.lolosia.keel.api.web.UserSnapshot
import moe.lolosia.keel.host.middleware.MiddlewarePhase
import moe.lolosia.keel.host.middleware.MiddlewarePipeline
import moe.lolosia.keel.host.middleware.MiddlewareRequest
import moe.lolosia.keel.host.middleware.MiddlewareResult
import moe.lolosia.keel.host.sse.HostSse
import moe.lolosia.keel.host.sse.HostSseContent

/** 极简 Ktor HTTP 前端：所有请求按插件路由表分发。 */
internal class JvmHttpServer(
    private val host: JvmHost,
    private val port: Int,
) {

    private var engine: EmbeddedServer<*, *>? = null

    fun start() {
        val server = embeddedServer(CIO, port = port) {
            configure()
        }
        server.start(wait = false)
        engine = server
    }

    fun stop() {
        kotlinx.coroutines.runBlocking { HostSse.closeAll() }
        runCatching { engine?.stop(1_000, 5_000) }
        engine = null
    }

    private fun Application.configure() {
        // 请求统计：与 Native 的 Monitoring 阶段一致，覆盖路由、站点与 404
        intercept(ApplicationCallPipeline.Monitoring) {
            val started = System.nanoTime()
            JvmMetrics.beginRequest()
            try {
                // 请求体只在这里读一次；小请求体留内存，大请求体交给在途队列。
                // 超过 1 GiB 硬上限时 capture 已经回了 413，不再进入路由。
                val storedBody = JvmRequestBodies.capture(call, call.request.httpMethod.value)
                if (storedBody != null) proceed()
            } finally {
                JvmRequestBodies.release(call)
                val micros = (System.nanoTime() - started) / 1_000
                val status = call.response.status()?.value ?: 0
                val remote = runCatching { call.request.local.remoteHost }.getOrNull()
                JvmMetrics.finishRequest(status, micros, remote)
            }
        }
        install(CORS) {
            anyHost()
            allowHeader("Authorization")
            allowHeader("Content-Type")
            allowMethod(HttpMethod.Get)
            allowMethod(HttpMethod.Post)
            allowMethod(HttpMethod.Put)
            allowMethod(HttpMethod.Delete)
            allowMethod(HttpMethod.Patch)
            allowMethod(HttpMethod.Options)
        }
        install(WebSockets) {
            // 控制帧（ping/pong/close）交给 Ktor，业务帧由插件会话处理
            pingPeriodMillis = 30_000
        }
        routing {
            webSocket("{...}") {
                serveWebSocket()
            }
            // SSE：POST 换标识 → GET 建流 → POST /sse/registry 补绑登录用户。
            // 建流请求由浏览器原生 EventSource 发出，带不了自定义头，所以永远是匿名的。
            post("/api/sse") {
                if (!call.request.headers[SSE_UPGRADE_HEADER].equals(SSE_UPGRADE_VALUE, ignoreCase = true)) {
                    call.respondText(
                        """{"code":400,"msg":"缺少 $SSE_UPGRADE_HEADER: $SSE_UPGRADE_VALUE"}""",
                        ContentType.Application.Json,
                        HttpStatusCode.BadRequest,
                    )
                    return@post
                }
                val id = HostSse.createId()
                call.respondText(
                    """{"code":200,"msg":"success","data":"$id"}""",
                    ContentType.Application.Json,
                )
            }
            get("/api/sse") {
                val id = call.request.queryParameters[SSE_ID_PARAM]?.trim()
                if (id.isNullOrEmpty()) {
                    call.respondText(
                        """{"code":400,"msg":"缺少查询参数 $SSE_ID_PARAM"}""",
                        ContentType.Application.Json,
                        HttpStatusCode.BadRequest,
                    )
                    return@get
                }
                call.respond(HostSseContent(HostSse.open(id)))
            }
            post("/api/sse/registry") {
                // 请求体已在 Monitoring 阶段读过，这里直接复用
                val body = JvmRequestBodies.get(call)?.memoryBytes() ?: ByteArray(0)
                val id = sseIdOf(body)
                if (id != null) {
                    val token = bearerToken(call.request.headers[HttpHeaders.Authorization])
                    val userId = token?.let { runCatching { host.auth.authenticate(it)?.id }.getOrNull() }
                    if (userId != null) HostSse.bind(id, userId)
                }
                call.respondText(
                    """{"code":200,"msg":"success","data":{"message":"success"}}""",
                    ContentType.Application.Json,
                )
            }
            route("{...}") {
                get { dispatch(call) }
                post { dispatch(call) }
                put { dispatch(call) }
                delete { dispatch(call) }
                patch { dispatch(call) }
            }
        }
    }

    /** WebSocket 握手：匹配插件注册的 ws 路由后交给会话转发。 */
    private suspend fun io.ktor.server.websocket.DefaultWebSocketServerSession.serveWebSocket() {
        val path = call.request.path()
        val match = host.matchWebSocket(path)
        if (match == null) {
            close(CloseReason(CloseReason.Codes.NORMAL, "no websocket route: $path"))
            return
        }
        val (plugin, route, params) = match
        val auth = resolveAuth(call.request.headers, path, route)
        if (auth is AuthOutcome.Denied) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, auth.message))
            return
        }
        val request = HttpRequest(
            method = call.request.httpMethod.value,
            path = path,
            query = call.request.queryParameters.entries().associate { it.key to it.value },
            headers = call.request.headers.entries()
                .associate { it.key to it.value.joinToString(",") },
            body = ByteArray(0),
            bodyLength = 0,
            remoteAddress = runCatching { call.request.local.remoteHost }.getOrNull(),
        )
        host.webSockets.serve(this, plugin, route, request, params, (auth as AuthOutcome.Allowed).user)
    }

    private suspend fun dispatch(call: ApplicationCall) {
        val method = call.request.httpMethod.value
        val path = call.request.path()

        // ingress：在读请求体之前；限流 / 拒绝可以完全不碰 body
        val ingress = MiddlewarePipeline.ingress(middlewareRequest(MiddlewarePhase.INGRESS, call))
        if (ingress is MiddlewareResult.Respond || ingress is MiddlewareResult.Reject) {
            respondMiddleware(call, ingress)
            return
        }

        if (method.equals("OPTIONS", ignoreCase = true)) {
            call.respondText("", status = HttpStatusCode.NoContent)
            return
        }

        // `GET /`：按插件 rootRedirect 做 302；没有站点时继续按路由匹配
        if (path == "/" && method.equals("GET", ignoreCase = true)) {
            val target = host.sites.rootRedirect()
            if (target != null) {
                call.response.headers.append(HttpHeaders.Location, target)
                call.respondText("", status = HttpStatusCode.Found)
                return
            }
        }

        // `/res/` 是资源保留命名空间：插件路由（包括根级通配）不得吞掉它
        val reserved = path == "/res" || path.startsWith("/res/")
        val readMethod = method.equals("GET", ignoreCase = true) ||
            method.equals("HEAD", ignoreCase = true)
        val match = if (reserved) null else host.match(method, path)
        if (match == null) {
            if (readMethod) {
                val site = host.sites.match(path)
                if (site != null) {
                    host.sites.serve(call, site)
                    return
                }
            }
            call.respondText("404 not found: $method $path", status = HttpStatusCode.NotFound)
            return
        }
        val (plugin, route, params) = match

        val auth = resolveAuth(call.request.headers, path, route)
        if (auth is AuthOutcome.Denied) {
            call.respondText(auth.message, status = HttpStatusCode.fromValue(auth.status))
            return
        }
        val user = (auth as AuthOutcome.Allowed).user

        // preRoute：鉴权之后、插件 handler 之前；脚本只能更严格，不能绕过 Host 的认证
        val preRoute = MiddlewarePipeline.preRoute(
            middlewareRequest(
                phase = MiddlewarePhase.PRE_ROUTE,
                call = call,
                userId = user?.id,
                pluginId = plugin.moduleId.toULong(),
                routeId = route.routeId,
                method = method,
                path = path,
            ),
        )
        if (preRoute is MiddlewareResult.Respond || preRoute is MiddlewareResult.Reject) {
            respondMiddleware(call, preRoute)
            return
        }

        // 请求体已在 Monitoring 阶段读过，这里直接复用，避免二次读流
        val storedBody = JvmRequestBodies.get(call) ?: JvmRequestBodies.memory(ByteArray(0))
        val headers = call.request.headers.entries()
            .associate { it.key to it.value.joinToString(",") }
        val query = call.request.queryParameters.entries()
            .associate { it.key to it.value }

        val request = HttpRequest(
            method = method,
            path = path,
            query = query,
            headers = headers,
            body = storedBody.memoryBytes(),
            streaming = storedBody.streaming,
            bodyStreamId = storedBody.id,
            bodyLength = storedBody.length,
            remoteAddress = runCatching { call.request.local.remoteHost }.getOrNull(),
        )

        val response = try {
            // 在途请求体：插件要等上传完成才可能应答，用更长的等待上限
            val timeout = if (storedBody.streaming) STREAMING_REQUEST_TIMEOUT_MS else REQUEST_TIMEOUT_MS
            host.handleHttp(plugin, route, request, params, user, timeout)
        } catch (t: Throwable) {
            host.error("HTTP 分发失败 $method $path：${t.message}")
            call.respondText(
                t.message ?: "plugin error",
                status = HttpStatusCode.InternalServerError,
            )
            return
        }

        // egress：插件响应写回之前；只允许改状态码与响应头，不能改 body
        val egress = MiddlewarePipeline.egress(
            middlewareRequest(
                phase = MiddlewarePhase.EGRESS,
                call = call,
                status = response.status,
                userId = user?.id,
                pluginId = plugin.moduleId.toULong(),
                routeId = route.routeId,
                method = method,
                path = path,
            ),
        )
        // 中间件头优先于插件头：同名时插件那一份直接丢弃，避免重复头
        val egressNames = egress.headers.keys.map { it.lowercase() }.toSet()
        egress.headers.forEach { (name, value) ->
            if (!name.equals(HttpHeaders.ContentType, ignoreCase = true) &&
                !name.equals(HttpHeaders.ContentLength, ignoreCase = true)
            ) {
                runCatching { call.response.headers.append(name, value) }
            }
        }
        response.headers.forEach { (name, value) ->
            if (!name.equals(HttpHeaders.ContentType, ignoreCase = true) &&
                !name.equals(HttpHeaders.ContentLength, ignoreCase = true) &&
                name.lowercase() !in egressNames
            ) {
                runCatching { call.response.headers.append(name, value) }
            }
        }

        val streamId = response.streamId
        val finalStatus = HttpStatusCode.fromValue(egress.status ?: response.status)
        val contentType = runCatching {
            ContentType.parse(response.contentType)
        }.getOrElse { ContentType.Text.Plain }
        val isHead = method.equals("HEAD", ignoreCase = true)

        // 流式响应：边拉边写，客户端断开时 finally 会让插件释放 Flow
        if (streamId != null && !isHead) {
            writeStream(call, plugin, streamId, contentType, finalStatus)
            return
        }
        if (streamId != null) {
            // HEAD 不写 body，但插件已经登记了流；显式关闭，避免 Flow 挂在插件里
            host.closeHttpStream(plugin, streamId)
        }
        if (isHead) {
            // HEAD 只回首部：插件可以给 Content-Length（不必把整个文件读进内存），
            // 没给时退回 body 的长度
            val length = response.headers.entries
                .firstOrNull { it.key.equals(HttpHeaders.ContentLength, ignoreCase = true) }
                ?.value
                ?: response.body.size.toString()
            call.response.headers.append(HttpHeaders.ContentLength, length)
            call.respondBytes(ByteArray(0), contentType, finalStatus)
        } else {
            call.respondBytes(response.body, contentType, finalStatus)
        }
    }

    /**
     * 把插件的流式响应写进 Ktor。
     *
     * 每次拉取都是一次跨运行时请求：Host 只负责转发与配对，等待发生在 Ktor 协程上；
     * 客户端断开时 `respondBytesWriter` 抛异常，finally 会发 CLOSE 让插件释放 Flow。
     */
    private suspend fun writeStream(
        call: ApplicationCall,
        plugin: JvmLoadedPlugin,
        streamId: String,
        contentType: ContentType,
        status: HttpStatusCode,
    ) {
        call.respondBytesWriter(contentType, status) {
            try {
                while (true) {
                    val chunk = host.pullHttpStreamChunk(plugin, streamId) ?: break
                    if (chunk.bytes.isNotEmpty()) writeFully(chunk.bytes)
                    if (chunk.eof) break
                }
            } finally {
                // 客户端断开时当前协程已取消；CLOSE 必须送出去，插件才能释放 Flow
                withContext(NonCancellable) { host.closeHttpStream(plugin, streamId) }
            }
        }
    }

    /** 构造中间件请求快照；body 不传给中间件。 */
    private fun middlewareRequest(
        phase: MiddlewarePhase,
        call: ApplicationCall,
        status: Int? = null,
        userId: String? = null,
        pluginId: ULong? = null,
        routeId: String? = null,
        method: String? = null,
        path: String? = null,
    ): MiddlewareRequest = MiddlewareRequest(
        phase = phase,
        method = method ?: call.request.httpMethod.value,
        path = path ?: call.request.path(),
        query = call.request.queryParameters.entries().associate { it.key to it.value },
        headers = call.request.headers.entries().associate { it.key to it.value.joinToString(",") },
        clientIp = runCatching { call.request.local.remoteHost }.getOrNull().orEmpty(),
        host = call.request.headers[HttpHeaders.Host].orEmpty(),
        traceId = "",
        userId = userId,
        pluginId = pluginId,
        routeId = routeId,
        status = status,
    )

    /** 中间件短路：Respond 直接写响应，Reject 走统一错误文本。 */
    private suspend fun respondMiddleware(call: ApplicationCall, result: MiddlewareResult) {
        when (result) {
            is MiddlewareResult.Respond -> {
                result.headers.forEach { (name, value) ->
                    runCatching { call.response.headers.append(name, value) }
                }
                val contentType = runCatching { ContentType.parse(result.contentType) }
                    .getOrElse { ContentType.Text.Plain }
                call.respondBytes(
                    result.body,
                    contentType,
                    HttpStatusCode.fromValue(result.status ?: 200),
                )
            }

            is MiddlewareResult.Reject -> call.respondText(
                result.message,
                status = HttpStatusCode.fromValue(result.status),
            )

            MiddlewareResult.Continue -> Unit

            is MiddlewareResult.Patch -> Unit
        }
    }

    private sealed interface AuthOutcome {
        class Allowed(val user: UserSnapshot?) : AuthOutcome
        class Denied(val status: Int, val message: String) : AuthOutcome
    }

    /**
     * 与 Native Host 一致的鉴权顺序：
     * 未安装授权实现 fail-closed → 解析 token → 富化授权快照 →
     * `/api/` 前缀未登录 401（白名单除外）→ `@Permission` 判定 403。
     */
    private suspend fun resolveAuth(
        headers: Headers,
        path: String,
        route: RouteDescriptor,
    ): AuthOutcome {
        if (route.permissions.isNotEmpty() && !host.auth.hasAuthorizer()) {
            host.warn("$path 需要权限 ${route.permissions.joinToString()}，但未安装授权实现")
            return AuthOutcome.Denied(503, "服务未安装授权实现")
        }

        val token = bearerToken(headers[HttpHeaders.Authorization])
        val authenticated = if (token == null) {
            null
        } else {
            try {
                host.auth.authenticate(token)
            } catch (e: JvmAuthUnavailableException) {
                host.warn("$path 认证失败：${e.message}")
                return AuthOutcome.Denied(503, e.message ?: "认证服务不可用")
            }
        }

        // 把授权规则并进请求快照，插件的 ctx.hasPermission 才能本地判定
        val user = if (authenticated == null) {
            null
        } else {
            try {
                host.auth.enrich(authenticated)
            } catch (e: JvmAuthUnavailableException) {
                // 只有需要权限判定的路由必须拒绝；其余路由按未富化快照执行
                if (route.permissions.isNotEmpty()) {
                    host.warn("$path 授权快照不可用：${e.message}")
                    return AuthOutcome.Denied(503, e.message ?: "授权服务不可用")
                }
                authenticated
            }
        }

        // 白名单只免「没登录就 401」，不免权限
        val needsLogin = path.startsWith("/api/") && !host.auth.isWhitelisted(path)
        if (needsLogin && user == null) {
            return AuthOutcome.Denied(401, "身份认证失败，请重新登录")
        }

        if (route.permissions.isNotEmpty()) {
            val userId = user?.id
                ?: return AuthOutcome.Denied(401, "身份认证失败，请重新登录")
            val granted = try {
                host.auth.authorize(userId, route.permissions)
            } catch (e: JvmAuthUnavailableException) {
                host.warn("$path 授权失败：${e.message}")
                return AuthOutcome.Denied(503, e.message ?: "授权服务不可用")
            }
            if (!granted) return AuthOutcome.Denied(403, "没有权限访问该资源")
        }

        return AuthOutcome.Allowed(user)
    }

    private fun bearerToken(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val trimmed = value.trim()
        if (!trimmed.startsWith("Bearer ", ignoreCase = true)) return null
        return trimmed.substring(7).trim().takeIf { it.isNotEmpty() }
    }

    /** 从 `/api/sse/registry` 的请求体里取 `sseId`；解析失败按未登记处理。 */
    private fun sseIdOf(body: ByteArray): String? {
        if (body.isEmpty()) return null
        return runCatching {
            Json.parseToJsonElement(body.decodeToString()).jsonObject["sseId"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private companion object {
        private const val SSE_UPGRADE_HEADER = "x-upgrade"
        private const val SSE_UPGRADE_VALUE = "event-source"
        private const val SSE_ID_PARAM = "eventSourceId"

        /** 普通请求等待插件应答的上限；与 Native 一致。 */
        private const val REQUEST_TIMEOUT_MS = 30_000L

        /** 在途请求体：插件要等上传完成才可能应答，用更长的等待上限。 */
        private const val STREAMING_REQUEST_TIMEOUT_MS = 10 * 60 * 1000L
    }
}
