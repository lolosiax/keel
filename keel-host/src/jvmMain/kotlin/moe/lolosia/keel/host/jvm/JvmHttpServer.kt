package moe.lolosia.keel.host.jvm

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import moe.lolosia.keel.api.web.HttpRequest
import moe.lolosia.keel.api.web.RouteDescriptor
import moe.lolosia.keel.api.web.UserSnapshot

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
        runCatching { engine?.stop(1_000, 5_000) }
        engine = null
    }

    private fun Application.configure() {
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

        val body = runCatching { call.receive<ByteArray>() }.getOrDefault(ByteArray(0))
        val headers = call.request.headers.entries()
            .associate { it.key to it.value.joinToString(",") }
        val query = call.request.queryParameters.entries()
            .associate { it.key to it.value }

        val request = HttpRequest(
            method = method,
            path = path,
            query = query,
            headers = headers,
            body = body,
            bodyLength = body.size.toLong(),
            remoteAddress = runCatching { call.request.local.remoteHost }.getOrNull(),
        )

        val response = try {
            host.handleHttp(plugin, route, request, params, user)
        } catch (t: Throwable) {
            host.error("HTTP 分发失败 $method $path：${t.message}")
            call.respondText(
                t.message ?: "plugin error",
                status = HttpStatusCode.InternalServerError,
            )
            return
        }

        val streamId = response.streamId
        val bytes = if (streamId != null) {
            val chunks = host.pullHttpStream(plugin, streamId)
            host.closeHttpStream(plugin, streamId)
            chunks.chunks.fold(ByteArray(0)) { acc, chunk -> acc + chunk }
        } else {
            response.body
        }

        response.headers.forEach { (name, value) ->
            runCatching { call.response.headers.append(name, value) }
        }
        val contentType = runCatching {
            ContentType.parse(response.contentType)
        }.getOrElse { ContentType.Text.Plain }
        call.respondBytes(
            bytes,
            contentType,
            HttpStatusCode.fromValue(response.status),
        )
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
}
