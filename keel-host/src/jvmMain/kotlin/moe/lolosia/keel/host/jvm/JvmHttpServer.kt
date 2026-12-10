package moe.lolosia.keel.host.jvm

import io.ktor.http.ContentType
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
import moe.lolosia.keel.api.web.HttpRequest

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
        routing {
            route("{...}") {
                get { dispatch(call) }
                post { dispatch(call) }
                put { dispatch(call) }
                delete { dispatch(call) }
                patch { dispatch(call) }
            }
        }
    }

    private suspend fun dispatch(call: ApplicationCall) {
        val method = call.request.httpMethod.value
        val path = call.request.path()

        if (method.equals("OPTIONS", ignoreCase = true)) {
            call.respondText("", status = HttpStatusCode.NoContent)
            return
        }

        val match = host.match(method, path)
        if (match == null) {
            call.respondText("404 not found: $method $path", status = HttpStatusCode.NotFound)
            return
        }
        val (plugin, route, params) = match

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
            host.handleHttp(plugin, route, request, params)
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
}
