package moe.lolosia.keel.api.web

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import moe.lolosia.keel.api.KeelServer
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.config.Config
import moe.lolosia.keel.api.host.*
import moe.lolosia.keel.api.service.ServiceWire

/**
 * `Context` 上的语法糖：核心契约只留组件，具体能力由这里按业务追加。
 *
 * - 本地字段（`plugin` / `server` / `config`）非 suspend，底层要求上下文
 *   与调用方在同一个运行时；跨插件句柄访问会立即失败。
 * - Web 能力（`request` / `user` / `query` …）是 suspend，走
 *   [WebRequestComponent] 契约，本地与句柄两种实现都成立。
 */

/** 插件运行时上下文；只有同运行时的 [LocalContext] 才有。 */
val Context.plugin: PluginContext
    get() = (this as? LocalContext)?.plugin ?: notLocal()

val Context.server: KeelServer get() = plugin.server

val Context.config: Config get() = plugin.config

/** 当前请求组件；非 Web 场景返回 null。 */
suspend fun Context.webRequestOrNull(): WebRequestComponent? =
    (this as? WebContext)?.webRequest()
        ?: component(WebRequestComponent.TYPE_ID) as? WebRequestComponent

/** 当前请求组件；不是 Web 上下文时抛异常。 */
suspend fun Context.requireWebRequest(): WebRequestComponent =
    webRequestOrNull() ?: error("ctx 不是 Web 上下文")

suspend fun Context.request(): HttpRequest = requireWebRequest().request()

suspend fun Context.pathParameters(): Map<String, String> = requireWebRequest().pathParameters()

suspend fun Context.user(): UserSnapshot? = requireWebRequest().user()

suspend fun Context.userId(): String? = user()?.id

suspend fun Context.query(name: String): String? = request().query[name]?.firstOrNull()

suspend fun Context.header(name: String): String? =
    request().headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

/** 完整请求体；大请求体请改用 [bodyStream]。 */
suspend fun Context.body(): ByteArray = request().body

/**
 * 按块读取请求体。
 *
 * 小请求体直接返回 `body` 一块；大请求体经 Host 分块拉取。
 * 上传尚未送达时 Host 回 `pending`，这里短暂等待后重试，不会阻塞插件调度器。
 * 只能在 Web handler 的本地上下文里调用，且只能读一次。
 */
suspend fun Context.bodyStream(): Flow<ByteArray> {
    val request = request()
    if (!request.streaming) {
        return if (request.body.isEmpty()) emptyFlow() else flowOf(request.body)
    }
    val streamId = request.bodyStreamId ?: return emptyFlow()
    val host = plugin.host
    return flow {
        while (true) {
            val reply = HttpBodyWire.decode(
                host.requestAsync(
                    HostSubjects.HTTP_BODY,
                    ServiceWire.encode(HttpBodyRequest.serializer(), HttpBodyRequest(streamId)),
                ),
            )
            if (reply.bytes.isNotEmpty()) emit(reply.bytes)
            if (reply.eof) break
            if (reply.pending) delay(BODY_RETRY_MS)
        }
    }
}

/** 在途请求体暂时没有数据时的重试间隔。 */
private const val BODY_RETRY_MS: Long = 5

/**
 * 读取完整请求体；超过 [maxBytes] 抛 413。
 *
 * 大文件上传请直接消费 [bodyStream]，不要一次性读入内存。
 */
suspend fun Context.bodyBytes(maxBytes: Int = DEFAULT_BODY_BYTES): ByteArray {
    val request = request()
    if (!request.streaming) {
        if (request.body.size > maxBytes) throw ApiException(413, "请求体超过 $maxBytes 字节")
        return request.body
    }
    if (request.bodyLength > maxBytes) throw ApiException(413, "请求体超过 $maxBytes 字节")
    val chunks = mutableListOf<ByteArray>()
    var total = 0
    bodyStream().collect { chunk ->
        total += chunk.size
        if (total > maxBytes) throw ApiException(413, "请求体超过 $maxBytes 字节")
        chunks += chunk
    }
    return ByteArray(total).also { result ->
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
    }
}

/** [bodyBytes] 的默认上限：16 MiB。 */
private const val DEFAULT_BODY_BYTES: Int = 16 * 1024 * 1024

/**
 * 与 backend 的 `ctx.hasPermission` 同义；未登录 / 权限不足返回 false。
 *
 * 判定用请求快照本地完成（`owner` 直接放行，其余按 `rules` 规则串），
 * 不产生跨运行时调用；自定义授权模型可以覆盖本扩展的调用点。
 */
suspend fun Context.hasPermission(permission: String): Boolean {
    val snapshot = user() ?: return false
    return snapshot.owner || Permissions.granted(snapshot.rules, permission)
}

private fun notLocal(): Nothing =
    error("ctx 不是本地上下文：跨插件句柄只能使用 Context 的公共组件方法")
