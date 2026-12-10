package moe.lolosia.keel.plugins.hello

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import moe.lolosia.keel.api.config.*
import moe.lolosia.keel.api.hostStats
import moe.lolosia.keel.api.http.*
import moe.lolosia.keel.api.web.*

/** 探针计数器：HTTP handler 在 compute 上并发执行，只用于冒烟观察。 */
@OptIn(ExperimentalAtomicApi::class)
private val probeActive = AtomicInt(0)

@OptIn(ExperimentalAtomicApi::class)
private val probePeak = AtomicInt(0)

@OptIn(ExperimentalAtomicApi::class)
private val probeCompleted = AtomicInt(0)

/**
 * 注解式路由的最小示例。
 *
 * 本文件只写业务：路由描述、参数绑定、JSON 信封与权限节点都由 `keel-router-ksp`
 * 在构建期生成（产物是同包的 `KeelPluginRoutes`）。
 */
@Controller("/api/hello")
object HelloController {

    /** 返回值是普通 `@Serializable` 类，生成器会包成 `{code,msg,data}`。 */
    @Serializable
    data class Greeting(
        val message: String,
        val user: String? = null,
        val echo: String? = null,
    )

    /** `@Body` 的入参类型。 */
    @Serializable
    data class Echo(val text: String)

    /**
     * 并发探针的返回体。
     *
     * [onWorkerThread] 固定为 false 说明 HTTP handler 已经跑在 compute 上；
     * [peak] 用来观察 1k 并发时是否真的并行。
     */
    @Serializable
    data class Probe(
        val echo: String?,
        val onWorkerThread: Boolean,
        val active: Int,
        val peak: Int,
        val completed: Int,
        val elapsedMs: Long,
        val hostValue: String? = null,
    )

    /** `GET /api/hello/greeting?name=...`：带权限声明，供 Host 聚合权限节点。 */
    @GET("/greeting")
    @Permission("hello.greeting")
    suspend fun greeting(ctx: Context, @Query("name") name: String?): Greeting =
        Greeting("hello from keel", ctx.userId(), name)

    /** `POST /api/hello/echo`：验证 JSON 请求体绑定。 */
    @POST("/echo")
    suspend fun echo(ctx: Context, @Body body: Echo): Greeting =
        Greeting("echo", ctx.userId(), body.text)

    /** `GET /api/hello/plain`：字符串返回值按 `text/plain` 原样输出，不包信封。 */
    @GET("/plain")
    fun plain(): String = "plain ok"

    /**
     * `GET /api/hello/fetch?url=...`：出站 HTTP 冒烟。
     *
     * 默认请求本机 `/healthz`；`requestBytes` 不按信封解包，适合任意文本 / 二进制响应。
     * 默认脚本 `guard` 以 outbound 中间件给所有出站请求补 `User-Agent`，
     * 命中 `/blocked` 的 URL 会被中间件直接拒绝。
     */
    @GET("/fetch")
    suspend fun fetch(ctx: Context, @Query("url") url: String?): Greeting {
        val port = runCatching { ctx.plugin.server.config.read<Int>("server.port") }.getOrDefault(7191)
        val target = url?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: "http://127.0.0.1:$port/healthz"
        val (status, bytes) = ctx.plugin.http.requestBytes(
            method = "GET",
            baseUrl = "",
            url = target,
            noLog = true,
        )
        return Greeting(
            "fetch",
            ctx.userId(),
            "url=$target status=$status body=${bytes.decodeToString().take(200)}",
        )
    }

    /**
     * `GET /api/hello/upload-out?url=&mb=8&raw=&stream=`：出站请求体对照冒烟。
     *
     * 三种请求体形态，目标默认对应能报字节数的入站路由：
     * - 默认 `HttpBody.Form` → `POST /api/hello/upload`（multipart，文件流式）；
     * - `raw=1` → `HttpBody.Bytes` → `POST /api/hello/raw`（一次性内存体，只用于对照）；
     * - `stream=1` → `HttpBody.Chunks` → `POST /api/hello/raw`（单段流式，非 multipart）。
     *
     * 三者数据量相同，用来区分「流式写体」与「一次性写体」的差异。
     */
    @GET("/upload-out")
    suspend fun uploadOut(
        ctx: Context,
        @Query("url") url: String?,
        @Query("mb") mb: Int?,
        @Query("raw") raw: Boolean?,
        @Query("stream") stream: Boolean?,
    ): Greeting {
        val megabytes = (mb ?: 8).coerceIn(1, 16)
        val total = megabytes * 1024 * 1024
        val port = runCatching { ctx.plugin.server.config.read<Int>("server.port") }.getOrDefault(7191)
        val explicit = url?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        val block = ByteArray(1024 * 1024) { 'k'.code.toByte() }

        if (raw == true || stream == true) {
            val target = explicit ?: "http://127.0.0.1:$port/api/hello/raw"
            val body = if (raw == true) {
                HttpBody.Bytes(ByteArray(total) { 'k'.code.toByte() })
            } else {
                HttpBody.Chunks(
                    flow {
                        var sent = 0
                        while (sent < total) {
                            emit(block)
                            sent += block.size
                        }
                    },
                )
            }
            val (status, bytes) = ctx.plugin.http.requestBytes(
                method = "POST",
                baseUrl = "",
                url = target,
                body = body,
                noLog = true,
            )
            return Greeting(
                if (raw == true) "upload-out-raw" else "upload-out-stream",
                ctx.userId(),
                "target=$target status=$status reply=${bytes.decodeToString().take(200)}",
            )
        }

        val target = explicit ?: "http://127.0.0.1:$port/api/hello/upload"
        val reply = ctx.plugin.http.post<Greeting>(
            baseUrl = "",
            url = target,
            body = HttpBody.Form(
                formData {
                    field("note", "streamed by ctx.http")
                    file(
                        name = "file",
                        fileName = "chunk-$megabytes.bin",
                        contentType = "application/octet-stream",
                        chunks = flow {
                            var sent = 0
                            while (sent < total) {
                                emit(block)
                                sent += block.size
                            }
                        },
                        size = total.toLong(),
                    )
                },
            ),
            noLog = true,
        )
        return Greeting("upload-out", ctx.userId(), "target=$target reply=${reply.echo}")
    }

    /** `GET /api/hello/stats`：读 Host 统计，确认出站计数与 Top Host 已累加。 */
    @GET("/stats")
    suspend fun stats(ctx: Context): Greeting {
        val snapshot = ctx.plugin.hostStats()
        val outbound = snapshot.outbound
        return Greeting(
            "stats",
            ctx.userId(),
            "outbound.total=${outbound.total} errors=${outbound.errors} blocked=${outbound.blocked} " +
                "hosts=${snapshot.outboundHosts.joinToString { "${it.host}:${it.hits}" }}",
        )
    }

    /** `GET /api/hello/stream`：验证 `ResponseBody.Stream` 的分块输出。 */
    @GET("/stream")
    fun stream(): HttpResponse = HttpResponse(
        headers = mapOf("Cache-Control" to "no-cache"),
        body = ResponseBody.Stream(
            flow = flow {
                repeat(3) { index ->
                    emit("chunk-${index + 1}\n".encodeToByteArray())
                    delay(20)
                }
            },
            contentType = "text/plain; charset=utf-8",
        ),
        envelope = false,
    )

    /** `POST /api/hello/raw`：流式读取请求体，只统计字节数。 */
    @POST("/raw")
    suspend fun raw(ctx: Context): Greeting {
        var total = 0L
        var chunks = 0
        ctx.bodyStream().collect {
            total += it.size
            chunks++
        }
        val request = ctx.request()
        return Greeting(
            "raw",
            ctx.userId(),
            "bytes=$total chunks=$chunks length=${request.bodyLength} streaming=${request.streaming}",
        )
    }

    /** `POST /api/hello/upload`：解析 multipart/form-data，返回字段名 / 文件名 / 大小。 */
    @POST("/upload")
    suspend fun upload(ctx: Context): Greeting {
        val part = ctx.multipart().firstOrNull { it.name == "file" }
            ?: throw ApiException(400, "缺少 file 字段")
        return Greeting(
            "upload",
            ctx.userId(),
            "name=${part.name} file=${part.fileName} bytes=${part.bytes.size} type=${part.contentType}",
        )
    }

    /**
     * `GET /api/hello/lua`：验证内嵌 Lua 的装载与调用。
     *
     * 默认脚本由 Host 在 onEnable 前装载；这里列举并调用 `summarize`。
     * 同一脚本还注册了 `scope=owner` 的 preRoute 中间件，`/api/hello/plain` 会被它返回 403。
     */
    @GET("/lua")
    suspend fun lua(ctx: Context): Greeting {
        val scripts = ctx.plugin.scripts.list()
        val audit = scripts.firstOrNull { it.name == "audit" }
            ?: throw ApiException(503, "audit 脚本未装载")
        val result = ctx.plugin.scripts.invoke(
            audit.handle,
            "summarize",
            buildJsonObject { put("text", "keel") },
        )
        return Greeting(
            "lua",
            ctx.userId(),
            "scripts=${scripts.joinToString { it.name }} result=$result",
        )
    }

    /** `GET /api/hello/config`：读插件私有配置，验证本地快照与启动期读取。 */
    @GET("/config")
    suspend fun config(ctx: Context): Greeting {
        val config = ctx.config.read<HelloConfig>()
        // 主线配置经 ctx.server.config 向 Host 取，不缓存写副本
        val serverName = ctx.server.config.read<String>("server.name")
        return Greeting(config.greeting, ctx.userId(), "repeat=${config.repeat} server=$serverName")
    }

    /** `POST /api/hello/config`：写入插件私有配置，Host 合并后保留 YAML 注释。 */
    @POST("/config")
    suspend fun writeConfig(ctx: Context, @Body body: Echo): Greeting {
        ctx.config.write(HelloConfig(greeting = body.text, repeat = body.text.length))
        val saved = ctx.config.read<HelloConfig>()
        return Greeting(saved.greeting, ctx.userId(), "repeat=${saved.repeat}")
    }

    /** `GET /api/hello/context`：直接使用本地 Context，与普通业务写法一致。 */
    @GET("/context")
    suspend fun context(ctx: Context): Greeting {
        val componentIds = mutableListOf<String>()
        for (component in ctx.components()) componentIds += component.id()
        return Greeting(
            "context",
            ctx.userId(),
            "components=${componentIds.joinToString(",")}",
        )
    }

    /**
     * `GET /api/hello/context-bridge`：跨界冒烟自检，不是业务写法。
     *
     * 用 `handleOf(ctx)` 模拟「另一个插件拿到的 Context」：登记由 `handleOf` 自动完成，
     * 之后的 `components()` / `webRequest()` 都经 Host 回环，覆盖代理编解码与句柄释放。
     * 真实业务里把 `ctx` 传给另一个插件的 API 时，这套动作由生成的代理完成。
     */
    @GET("/context-bridge")
    suspend fun contextBridge(ctx: Context): Greeting {
        val directory = ctx.plugin.publicApi
        val proxy = WebContextProxy(directory.handleOf(ctx), directory)
        val componentIds = mutableListOf<String>()
        for (component in proxy.components()) componentIds += component.id()
        val path = proxy.webRequest()?.request()?.path
        return Greeting(
            "context-bridge",
            ctx.userId(),
            "handle=${directory.handleOf(ctx)} components=${componentIds.joinToString(",")} path=$path",
        )
    }

    /**
     * `GET /api/hello/probe?ms=&echo=&host=`：并发 / 调度器 / broker 探针。
     *
     * - `ms` 延时多少毫秒（0..30000），用来制造慢请求；
     * - `echo` 原样回显，便于核对响应与请求的配对；
     * - `host=true` 时在 handler 内读一次 Host 配置，验证 `ctx.*` 从 compute 线程走 broker。
     *
     * 返回里的 `onWorkerThread` 应为 false、`peak` 应大于 1，否则说明入口仍然是串行的。
     */
    @GET("/probe")
    @OptIn(ExperimentalAtomicApi::class)
    suspend fun probe(
        ctx: Context,
        @Query("ms") ms: Int?,
        @Query("echo") echo: String?,
        @Query("host") host: Boolean?,
    ): Probe {
        val delayMs = (ms ?: 0).coerceIn(0, 30_000)
        val start = TimeSource.Monotonic.markNow()
        val active = probeActive.addAndFetch(1)
        if (active > probePeak.load()) probePeak.store(active)
        try {
            if (delayMs > 0) delay(delayMs.toLong())
            // 主线配置里不一定有 server.name；探针只关心「从 compute 线程能走通 broker」
            val hostValue = if (host == true) {
                runCatching { ctx.server.config.read<String>("server.name") }.getOrNull()
            } else {
                null
            }
            return Probe(
                echo = echo,
                onWorkerThread = ctx.plugin.dispatchers.onWorkerThread,
                active = probeActive.load(),
                peak = probePeak.load(),
                completed = probeCompleted.load(),
                elapsedMs = start.elapsedNow().inWholeMilliseconds,
                hostValue = hostValue,
            )
        } finally {
            probeActive.addAndFetch(-1)
            probeCompleted.addAndFetch(1)
        }
    }

    /**
     * `GET /api/hello/worker-only`：验证 WorkerOnly 边界。
     *
     * HTTP handler 已经在 compute 上，直接注册路由必须抛 `WrongThreadException`；
     * 业务代码收到该异常时应在协程里用 `ctx.onWorker { ctx.routes.register(...) }`。
     */
    @GET("/worker-only")
    suspend fun workerOnly(ctx: Context): Greeting {
        val error = runCatching {
            ctx.plugin.routes.register(
                RouteDescriptor(method = "GET", path = "/api/hello/never", routeId = "hello.never"),
            ) { HttpResponse(status = 204, body = ResponseBody.Empty) }
        }.exceptionOrNull()
        return Greeting(
            "worker-only",
            ctx.userId(),
            "rejected=${error != null} message=${error?.message}",
        )
    }
}
