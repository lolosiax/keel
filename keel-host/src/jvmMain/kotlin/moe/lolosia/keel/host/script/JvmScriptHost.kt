package moe.lolosia.keel.host.script

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import moe.lolosia.keel.api.scripts.ScriptHandle
import moe.lolosia.keel.api.scripts.ScriptInfo
import moe.lolosia.keel.api.scripts.ScriptListReply
import moe.lolosia.keel.api.scripts.ScriptLoadReply
import moe.lolosia.keel.api.scripts.ScriptLoadRequest
import moe.lolosia.keel.api.scripts.ScriptMiddlewareSpec
import moe.lolosia.keel.api.scripts.ScriptModuleRequest
import moe.lolosia.keel.host.jvm.JvmHost
import moe.lolosia.keel.host.jvm.JvmLoadedPlugin
import moe.lolosia.keel.host.middleware.MiddlewareFailure
import moe.lolosia.keel.host.middleware.MiddlewarePhase
import moe.lolosia.keel.host.middleware.MiddlewareRegistry
import moe.lolosia.keel.host.middleware.MiddlewareRequest
import moe.lolosia.keel.host.middleware.MiddlewareResult
import moe.lolosia.keel.host.middleware.MiddlewareScope
import moe.lolosia.keel.host.middleware.MiddlewareSpec

/**
 * JVM 调试回路的脚本生命周期表。
 *
 * 与 Native 的 `ScriptHost` 一一对应：
 * - `plugin.json.scripts` 的默认脚本与 `lua/` 模块在插件启动前装载；
 * - Host 只保存「owner → 脚本 → 中间件声明」，脚本状态都在 [JvmScriptEngine]；
 * - outbox 与脚本日志由后台线程定时 drain，转成插件消息与 Host 日志。
 */
internal class JvmScriptHost(private val host: JvmHost) {

    /** 单条脚本的 Host 侧元信息；引擎不保存 autoLoad 与中间件声明。 */
    private class Meta(
        val name: String,
        val autoLoad: Boolean,
        val middleware: MutableList<ScriptMiddlewareSpec> = mutableListOf(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** moduleId → (handle → 元信息)。 */
    private val meta = mutableMapOf<Long, MutableMap<Long, Meta>>()

    /** outbox / 日志的 drain 间隔；与 Native 的泵线程一致。 */
    private val drainIntervalMs = 100L

    private var drainer: ScheduledExecutorService? = null

    fun start() {
        if (drainer != null) return
        val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "keel-script-drain").apply { isDaemon = true }
        }
        executor.scheduleWithFixedDelay(
            {
                runCatching { drain() }
                    .onFailure { host.warn("脚本 drain 失败：${it.message}") }
            },
            drainIntervalMs,
            drainIntervalMs,
            TimeUnit.MILLISECONDS,
        )
        drainer = executor
    }

    fun stop() {
        drainer?.shutdownNow()
        drainer = null
    }

    /**
     * 插件启用前：登记 `lua/` 模块，装载 `scripts.defaults` 里 autoLoad 的脚本，
     * 并注册声明的中间件。
     *
     * 单条失败只记日志，不影响插件本身启动。
     */
    fun prepare(plugin: JvmLoadedPlugin) {
        val manifest = plugin.manifest
        val scripts = manifest.scripts ?: return
        if (!scripts.runtime.equals("lua", ignoreCase = true)) {
            host.warn("${manifest.id} 的 scripts.runtime=${scripts.runtime} 尚未支持（JVM 只有 lua）")
            return
        }

        val owner = manifest.id
        val modules = runCatching { plugin.classpath.list("lua/") }
            .onFailure { host.warn("$owner 的 lua/ 目录读取失败：${it.message}") }
            .getOrElse { return }
        modules.filter { it.endsWith(".lua") }.forEach { path ->
            val source = runCatching { plugin.classpath.read(path)?.decodeToString() }.getOrNull()
            if (source == null) {
                host.warn("$owner 的脚本模块读取失败：$path")
                return@forEach
            }
            runCatching { JvmScriptEngine.loadModule(owner, moduleNameOf(path), source) }
                .onFailure { host.warn("$owner 的模块 $path 登记失败：${it.message}") }
        }

        scripts.defaults.filter { it.autoLoad }.forEach { default ->
            val source = runCatching { plugin.classpath.read(default.entry)?.decodeToString() }.getOrNull()
            if (source == null) {
                host.warn("$owner 缺少默认脚本：${default.entry}")
                return@forEach
            }
            runCatching {
                val handle = JvmScriptEngine.loadScript(owner, default.name, source)
                remember(plugin.moduleId, handle, Meta(default.name, autoLoad = true))
                default.middleware?.let { spec ->
                    registerMiddleware(plugin.moduleId, owner, handle, spec)
                }
                host.info("$owner 装载脚本 ${default.name}（handle=$handle）")
            }.onFailure {
                host.warn("$owner 装载默认脚本 ${default.name} 失败：${it.message}")
            }
        }
    }

    /** 运行时 `ctx.scripts.load`。 */
    fun load(pluginId: Long, owner: String, request: ScriptLoadRequest): ScriptLoadReply {
        val handle = JvmScriptEngine.loadScript(owner, request.name, request.source)
        remember(pluginId, handle, Meta(request.name, request.autoLoad))
        return ScriptLoadReply(handle = handle)
    }

    /** 运行时 `ctx.scripts.loadModule`。 */
    fun loadModule(owner: String, request: ScriptModuleRequest) {
        JvmScriptEngine.loadModule(owner, request.name, request.source)
    }

    /** 运行时 `ctx.scripts.list`；把引擎字段与本地 autoLoad / 中间件声明合并。 */
    fun list(pluginId: Long, owner: String): ScriptListReply {
        val raw = JvmScriptEngine.listScripts(owner) ?: return ScriptListReply()
        val array = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrElse {
            host.warn("$owner 的脚本列表无法解析：${it.message}")
            return ScriptListReply()
        }
        val local = meta[pluginId].orEmpty()
        val scripts = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val handle = (obj["handle"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            val info = local[handle]
            ScriptInfo(
                handle = ScriptHandle(handle),
                name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: info?.name.orEmpty(),
                generation = (obj["generation"] as? JsonPrimitive)?.longOrNull ?: 0L,
                sizeBytes = ((obj["sizeBytes"] as? JsonPrimitive)?.longOrNull ?: 0L).toInt(),
                loadedAtMs = (obj["loadedAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                autoLoad = info?.autoLoad ?: false,
                middleware = info?.middleware?.toList().orEmpty(),
            )
        }
        val live = scripts.mapTo(mutableSetOf()) { it.handle.value }
        meta[pluginId]?.keys?.retainAll(live)
        return ScriptListReply(scripts)
    }

    /** 运行时 `ctx.scripts.unload`：先撤中间件，再让引擎标记删除。 */
    fun unload(pluginId: Long, owner: String, handle: Long) {
        MiddlewareRegistry.unregister(pluginId.toULong(), middlewareName(handle))
        meta[pluginId]?.remove(handle)
        JvmScriptEngine.unloadScript(owner, handle)
    }

    /** 运行时 `ctx.scripts.registerMiddleware`。 */
    fun registerMiddleware(pluginId: Long, owner: String, handle: Long, spec: ScriptMiddlewareSpec) {
        val phase = MiddlewarePhase.parse(spec.phase)
            ?: throw IllegalArgumentException("未知中间件阶段：${spec.phase}")
        val uid = pluginId.toULong()
        val scope = when (spec.scope.trim().lowercase()) {
            "global" -> MiddlewareScope.Global
            "owner", "" -> MiddlewareScope.Owner(uid)
            "prefix" -> MiddlewareScope.Prefix(
                spec.prefix?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("scope=prefix 需要 prefix 路径"),
            )

            else -> throw IllegalArgumentException("未知中间件作用域：${spec.scope}")
        }
        val onError = when (spec.onError?.trim()?.lowercase()) {
            "reject" -> MiddlewareFailure.REJECT
            "continue" -> MiddlewareFailure.CONTINUE
            else -> null
        }
        MiddlewareRegistry.register(
            owner = uid,
            name = middlewareName(handle),
            spec = MiddlewareSpec(
                phase = phase,
                scope = scope,
                order = spec.order,
                onError = onError,
            ),
        ) { request -> runMiddleware(owner, handle, request) }

        val entry = meta[pluginId]?.get(handle) ?: return
        entry.middleware.removeAll { it.phase.equals(spec.phase, ignoreCase = true) }
        entry.middleware += spec
    }

    /** 运行时 `ctx.scripts.unregisterMiddleware`。 */
    fun unregisterMiddleware(pluginId: Long, handle: Long) {
        MiddlewareRegistry.unregister(pluginId.toULong(), middlewareName(handle))
        meta[pluginId]?.get(handle)?.middleware?.clear()
    }

    /** 插件停用 / 重载：撤销中间件、脚本、模块、outbox 与日志。 */
    fun unloadOwner(pluginId: Long, owner: String) {
        meta.remove(pluginId)?.keys?.forEach { handle ->
            MiddlewareRegistry.unregister(pluginId.toULong(), middlewareName(handle))
        }
        MiddlewareRegistry.removeOwner(pluginId.toULong())
        JvmScriptEngine.unloadOwner(owner)
    }

    // ——— drain ———

    private fun drain() {
        JvmScriptEngine.pollOutbox()?.let(::forwardOutbox)
        JvmScriptEngine.drainLogs()?.let(::forwardLogs)
    }

    private fun forwardOutbox(raw: String) {
        val array = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return
        array.forEach { element ->
            val obj = element as? JsonObject ?: return@forEach
            fun field(name: String): String? =
                (obj[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

            val owner = field("owner") ?: return@forEach
            val script = field("script")
            val target = field("target") ?: return@forEach
            val channel = field("channel") ?: return@forEach
            val payload = obj["payload"]?.toString() ?: "null"
            val resolved = if (target == "owner") owner else target
            val scopedChannel = if (script.isNullOrBlank()) "lua/$channel" else "lua/$script/$channel"
            host.postScriptMessage(owner, resolved, scopedChannel, payload.encodeToByteArray())
        }
    }

    private fun forwardLogs(raw: String) {
        val array = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return
        array.forEach { element ->
            val obj = element as? JsonObject ?: return@forEach
            val owner = (obj["owner"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val message = (obj["message"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            val level = when ((obj["level"] as? JsonPrimitive)?.contentOrNull) {
                "ERROR" -> 4
                "WARN" -> 3
                "DEBUG" -> 1
                "TRACE" -> 0
                else -> 2
            }
            host.scriptLog(owner, level, message)
        }
    }

    // ——— 中间件调用 ———

    private suspend fun runMiddleware(
        owner: String,
        handle: Long,
        request: MiddlewareRequest,
    ): MiddlewareResult = withContext(Dispatchers.Default) {
        val result = JvmScriptEngine.invoke(owner, handle, "handle", middlewareRequestJson(request))
        parseMiddlewareResult(result)
    }

    private fun middlewareRequestJson(request: MiddlewareRequest): String = buildJsonObject {
        put("phase", request.phase.wireName)
        put("method", request.method)
        put("path", request.path)
        putJsonObject("query") {
            request.query.forEach { (key, values) ->
                putJsonArray(key) { values.forEach { add(JsonPrimitive(it)) } }
            }
        }
        putJsonObject("headers") { request.headers.forEach { (key, value) -> put(key, value) } }
        put("remote", request.clientIp)
        put("host", request.host)
        put("traceId", request.traceId)
        put("url", request.url)
        request.userId?.let { put("userId", it) }
        request.pluginId?.let { put("pluginId", it.toLong()) }
        request.routeId?.let { put("routeId", it) }
        request.status?.let { put("status", it) }
    }.toString()

    private fun parseMiddlewareResult(text: String?): MiddlewareResult {
        if (text.isNullOrBlank()) return MiddlewareResult.Continue
        val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: return MiddlewareResult.Continue
        fun primitive(name: String): JsonPrimitive? = obj[name] as? JsonPrimitive
        fun headers(): Map<String, String> = (obj["headers"] as? JsonObject).orEmpty()
            .mapNotNull { (key, value) ->
                (value as? JsonPrimitive)?.contentOrNull?.let { key to it }
            }
            .toMap()

        return when (primitive("action")?.contentOrNull) {
            "continue" -> {
                val patch = headers()
                if (patch.isEmpty()) MiddlewareResult.Continue else MiddlewareResult.Patch(patch)
            }

            "respond" -> MiddlewareResult.Respond(
                status = primitive("status")?.intOrNull,
                headers = headers(),
                body = (primitive("body")?.contentOrNull ?: "").encodeToByteArray(),
                contentType = primitive("contentType")?.contentOrNull
                    ?: "text/plain; charset=utf-8",
            )

            "reject" -> MiddlewareResult.Reject(
                status = primitive("status")?.intOrNull ?: 403,
                message = primitive("message")?.contentOrNull ?: "forbidden",
            )

            else -> MiddlewareResult.Continue
        }
    }

    private fun remember(pluginId: Long, handle: Long, entry: Meta) {
        meta.getOrPut(pluginId) { mutableMapOf() }[handle] = entry
    }

    /** 中间件注册名按 handle 区分，卸载时能精确移除。 */
    private fun middlewareName(handle: Long): String = "script:$handle"

    /** `lua/util.lua` → `util`，`lua/lib/http.lua` → `lib.http`，`lua/lib/init.lua` → `lib`。 */
    private fun moduleNameOf(path: String): String {
        val name = path.removePrefix("lua/").removeSuffix(".lua").replace('/', '.')
        return when {
            name == "init" -> name
            name.endsWith(".init") -> name.removeSuffix(".init")
            else -> name
        }
    }
}
