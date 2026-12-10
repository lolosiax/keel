package moe.lolosia.keel.host.script

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.scripts.ScriptHandle
import moe.lolosia.keel.api.scripts.ScriptInfo
import moe.lolosia.keel.api.scripts.ScriptListReply
import moe.lolosia.keel.api.scripts.ScriptLoadReply
import moe.lolosia.keel.api.scripts.ScriptLoadRequest
import moe.lolosia.keel.api.scripts.ScriptMiddlewareSpec
import moe.lolosia.keel.api.scripts.ScriptModuleRequest
import moe.lolosia.keel.host.capability.HostCapabilities
import moe.lolosia.keel.host.capability.ScriptCapability
import moe.lolosia.keel.host.capability.drainLogs
import moe.lolosia.keel.host.capability.invokeScript
import moe.lolosia.keel.host.capability.listScripts
import moe.lolosia.keel.host.capability.loadModule
import moe.lolosia.keel.host.capability.loadScript
import moe.lolosia.keel.host.capability.pollOutbox
import moe.lolosia.keel.host.capability.unloadOwner
import moe.lolosia.keel.host.capability.unloadScript
import moe.lolosia.keel.host.currentTimeMillis
import moe.lolosia.keel.host.middleware.MiddlewareFailure
import moe.lolosia.keel.host.middleware.MiddlewarePhase
import moe.lolosia.keel.host.middleware.MiddlewareRegistry
import moe.lolosia.keel.host.middleware.MiddlewareRequest
import moe.lolosia.keel.host.middleware.MiddlewareResult
import moe.lolosia.keel.host.middleware.MiddlewareScope
import moe.lolosia.keel.host.middleware.MiddlewareSpec
import moe.lolosia.keel.host.plugin.HostPlugins
import moe.lolosia.keel.host.plugin.HostPump
import moe.lolosia.keel.host.plugin.LoadedPlugin

/**
 * 脚本生命周期的权威表。
 *
 * - 默认脚本与 `lua/` 下的模块在插件 `onEnable` 之前装载；
 * - Host 只保存「owner 的脚本 → 中间件声明」这一层元信息，脚本状态都在 C 引擎里；
 * - outbox 与脚本日志由泵线程定时 drain，转成插件消息与 Host 日志。
 *
 * 所有方法都在事件泵线程调用（[invokeScript] 除外：它在请求线程上直接进 C 引擎）。
 */
internal object ScriptHost {

    /** 单条脚本的 Host 侧元信息；C 引擎不保存 autoLoad / 中间件声明。 */
    private class Meta(
        val name: String,
        val autoLoad: Boolean,
        val middleware: MutableList<ScriptMiddlewareSpec> = mutableListOf(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** pluginId → (handle → 元信息)。 */
    private val meta = mutableMapOf<ULong, MutableMap<ULong, Meta>>()

    /** outbox / 日志的 drain 间隔。 */
    private const val DRAIN_INTERVAL_MS = 100L

    private var nextDrainMs = 0L

    private fun capability(): ScriptCapability? = HostCapabilities.scriptCapability()

    /**
     * 插件启用前：登记 `lua/` 下的模块，装载 `scripts.defaults` 里 autoLoad 的脚本，
     * 并注册声明的中间件。
     *
     * 任何一条失败都只记录日志，不影响插件本身启动。
     */
    fun prepare(pluginId: ULong, loaded: LoadedPlugin) {
        val manifest = loaded.manifest
        val scripts = manifest.scripts ?: return
        val capability = capability()
        if (capability == null) {
            Log.warn(
                "${manifest.id} 声明了 scripts，但 Host 没有可用的 lua 能力包",
                tag = "Script",
            )
            return
        }
        if (!scripts.runtime.equals("lua", ignoreCase = true)) {
            Log.warn(
                "${manifest.id} 的 scripts.runtime=${scripts.runtime} 尚未支持（P2 只有 lua）",
                tag = "Script",
            )
            return
        }

        val owner = manifest.id
        val classpath = loaded.classpathRef
        val modules = runCatching { classpath.list("lua/") }
            .onFailure { Log.warn("${owner} 的 lua/ 目录读取失败：${it.message}", tag = "Script") }
            .getOrElse { return }
        modules.filter { it.endsWith(".lua") }.forEach { path ->
            val source = runCatching { classpath.read(path)?.decodeToString() }.getOrNull()
            if (source == null) {
                Log.warn("$owner 的脚本模块读取失败：$path", tag = "Script")
                return@forEach
            }
            runCatching { capability.loadModule(owner, moduleNameOf(path), source) }
                .onFailure { Log.warn("$owner 的模块 $path 登记失败：${it.message}", tag = "Script") }
        }

        scripts.defaults.filter { it.autoLoad }.forEach { default ->
            val source = runCatching { classpath.read(default.entry)?.decodeToString() }.getOrNull()
            if (source == null) {
                Log.warn("$owner 缺少默认脚本：${default.entry}", tag = "Script")
                return@forEach
            }
            runCatching {
                val handle = capability.loadScript(owner, default.name, source)
                remember(pluginId, handle, Meta(default.name, autoLoad = true))
                default.middleware?.let { spec ->
                    registerMiddleware(pluginId, owner, handle, spec)
                }
                Log.info("$owner 装载脚本 ${default.name}（handle=$handle）", tag = "Script")
            }.onFailure {
                Log.warn("$owner 装载默认脚本 ${default.name} 失败：${it.message}", tag = "Script")
            }
        }
    }

    /** 运行时 `ctx.scripts.load`。 */
    fun load(pluginId: ULong, owner: String, request: ScriptLoadRequest): ScriptLoadReply {
        val capability = capability() ?: throw IllegalStateException("Host 没有可用的 lua 能力包")
        val handle = capability.loadScript(owner, request.name, request.source)
        remember(pluginId, handle, Meta(request.name, request.autoLoad))
        return ScriptLoadReply(handle = handle.toLong())
    }

    /** 运行时 `ctx.scripts.loadModule`。 */
    fun loadModule(owner: String, request: ScriptModuleRequest) {
        val capability = capability() ?: throw IllegalStateException("Host 没有可用的 lua 能力包")
        capability.loadModule(owner, request.name, request.source)
    }

    /** 运行时 `ctx.scripts.list`；把 C 引擎的字段与本地的 autoLoad / 中间件声明合并。 */
    fun list(pluginId: ULong, owner: String): ScriptListReply {
        val capability = capability() ?: return ScriptListReply()
        val raw = capability.listScripts(owner) ?: return ScriptListReply()
        val array = runCatching {
            json.parseToJsonElement(raw).jsonArray
        }.getOrElse {
            Log.warn("$owner 的脚本列表无法解析：${it.message}", tag = "Script")
            return ScriptListReply()
        }
        val local = meta[pluginId].orEmpty()
        val scripts = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val handle = (obj["handle"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            val info = local[handle.toULong()]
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
        val live = scripts.mapTo(mutableSetOf()) { it.handle.value.toULong() }
        meta[pluginId]?.keys?.retainAll(live)
        return ScriptListReply(scripts)
    }

    /** 运行时 `ctx.scripts.unload`：先撤中间件，再让引擎标记删除。 */
    fun unload(pluginId: ULong, owner: String, handle: Long) {
        MiddlewareRegistry.unregister(pluginId, middlewareName(handle.toULong()))
        meta[pluginId]?.remove(handle.toULong())
        val capability = capability() ?: return
        runCatching { capability.unloadScript(owner, handle.toULong()) }
            .onFailure { Log.warn("$owner 卸载脚本 $handle 失败：${it.message}", tag = "Script") }
    }

    /** 运行时 `ctx.scripts.registerMiddleware`。 */
    fun registerMiddleware(pluginId: ULong, owner: String, handle: ULong, spec: ScriptMiddlewareSpec) {
        val phase = MiddlewarePhase.parse(spec.phase)
            ?: throw IllegalArgumentException("未知中间件阶段：${spec.phase}")
        val scope = when (spec.scope.trim().lowercase()) {
            "global" -> MiddlewareScope.Global
            "owner", "" -> MiddlewareScope.Owner(pluginId)
            "prefix" -> MiddlewareScope.Prefix(
                spec.prefix?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("scope=prefix 需要 prefix 路径")
            )

            else -> throw IllegalArgumentException("未知中间件作用域：${spec.scope}")
        }
        val onError = when (spec.onError?.trim()?.lowercase()) {
            "reject" -> MiddlewareFailure.REJECT
            "continue" -> MiddlewareFailure.CONTINUE
            else -> null
        }
        val name = middlewareName(handle)
        MiddlewareRegistry.register(
            owner = pluginId,
            name = name,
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
    fun unregisterMiddleware(pluginId: ULong, handle: Long) {
        MiddlewareRegistry.unregister(pluginId, middlewareName(handle.toULong()))
        meta[pluginId]?.get(handle.toULong())?.middleware?.clear()
    }

    /** 插件停用 / 启动失败：撤销中间件、脚本、模块、outbox 与日志。 */
    fun unloadOwner(pluginId: ULong, owner: String) {
        meta.remove(pluginId)?.keys?.forEach { handle ->
            MiddlewareRegistry.unregister(pluginId, middlewareName(handle))
        }
        MiddlewareRegistry.removeOwner(pluginId)
        val capability = capability() ?: return
        runCatching { capability.unloadOwner(owner) }
            .onFailure { Log.warn("$owner 的脚本清理失败：${it.message}", tag = "Script") }
    }

    /**
     * 定时把 C 引擎的 outbox / 日志转成插件消息与 Host 日志。
     *
     * 由泵线程调用；没有脚本能力或未到间隔时立即返回。
     */
    fun drain() {
        val capability = capability() ?: return
        val now = currentTimeMillis()
        if (now < nextDrainMs) return
        nextDrainMs = now + DRAIN_INTERVAL_MS

        runCatching { capability.pollOutbox() }.getOrNull()?.let(::forwardOutbox)
        runCatching { capability.drainLogs() }.getOrNull()?.let(::forwardLogs)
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
            val source = HostPlugins.find(owner)?.takeIf { it.enabled }?.pluginId
            if (source == null) {
                Log.warn("脚本消息的来源插件不可用：$owner", tag = "Script")
                return@forEach
            }
            val scopedChannel = if (script.isNullOrBlank()) "lua/$channel" else "lua/$script/$channel"
            HostPump.postScriptMessage(
                source = source,
                target = resolved,
                channel = scopedChannel,
                payload = payload.encodeToByteArray(),
            )
        }
    }

    private fun forwardLogs(raw: String) {
        val array = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return
        array.forEach { element ->
            val obj = element as? JsonObject ?: return@forEach
            val owner = (obj["owner"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val message = (obj["message"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            when ((obj["level"] as? JsonPrimitive)?.contentOrNull) {
                "ERROR" -> Log.error("[$owner] $message", tag = "Script")
                "WARN" -> Log.warn("[$owner] $message", tag = "Script")
                "DEBUG" -> Log.debug("[$owner] $message", tag = "Script")
                else -> Log.info("[$owner] $message", tag = "Script")
            }
        }
    }

    /** 中间件调用：在脚本线程池上执行，结果转成 [MiddlewareResult]。 */
    private suspend fun runMiddleware(
        owner: String,
        handle: ULong,
        request: MiddlewareRequest,
    ): MiddlewareResult = withContext(Dispatchers.Default) {
        val capability = capability() ?: return@withContext MiddlewareResult.Continue
        val result = capability.invokeScript(
            owner = owner,
            handle = handle,
            function = "handle",
            argsJson = middlewareRequestJson(request),
        )
        parseMiddlewareResult(result)
    }

    private fun middlewareRequestJson(request: MiddlewareRequest): String = buildJsonObject {
        put("phase", request.phase.wireName)
        put("method", request.method)
        put("path", request.path)
        putJsonObject("query") {
            request.query.forEach { (key, values) ->
                putJsonArray(key) { values.forEach { add(it) } }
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

    private fun remember(pluginId: ULong, handle: ULong, entry: Meta) {
        meta.getOrPut(pluginId) { mutableMapOf() }[handle] = entry
    }

    /** 中间件注册名按 handle 区分，卸载时能精确移除。 */
    private fun middlewareName(handle: ULong): String = "script:$handle"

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
