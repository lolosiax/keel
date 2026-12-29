package moe.lolosia.keel.api.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import moe.lolosia.keel.abi.jvm.KeelScriptBridge
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.scripts.ScriptHandle
import moe.lolosia.keel.api.scripts.ScriptInfo
import moe.lolosia.keel.api.scripts.ScriptListReply
import moe.lolosia.keel.api.scripts.ScriptLoadReply
import moe.lolosia.keel.api.scripts.ScriptLoadRequest
import moe.lolosia.keel.api.scripts.ScriptMiddlewareRequest
import moe.lolosia.keel.api.scripts.ScriptMiddlewareSpec
import moe.lolosia.keel.api.scripts.ScriptModuleRequest
import moe.lolosia.keel.api.scripts.ScriptOptions
import moe.lolosia.keel.api.scripts.ScriptRuntime
import moe.lolosia.keel.api.scripts.ScriptUnloadRequest
import moe.lolosia.keel.api.scripts.Scripts
import moe.lolosia.keel.api.service.ServiceWire

/**
 * 插件侧的 [Scripts] 实现（JVM 调试回路）。
 *
 * - 装载 / 列举 / 卸载 / 中间件声明走 Host：Host 校验 owner、维护中间件表；
 * - [invoke] / [post] 直接调用 Host 的引擎（parent-first 的 [KeelScriptBridge]），
 *   [invoke] 切到 `compute` 线程，避免阻塞 Worker 事件泵；
 * - [post] 只写引擎 outbox，由 Host 定时转发。
 */
internal object JvmScripts : Scripts {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun owner(): String =
        JvmWorker.metadata?.id ?: throw IllegalStateException("插件上下文尚未就绪")

    private fun provider() = KeelScriptBridge.provider
        ?: throw IllegalStateException("Host 未安装 lua 脚本能力")

    private fun requireRuntime(runtime: ScriptRuntime) {
        if (runtime != ScriptRuntime.LUA) {
            throw UnsupportedOperationException("当前只有 Lua 脚本运行时：$runtime")
        }
    }

    override suspend fun load(
        name: String,
        source: String,
        runtime: ScriptRuntime,
        options: ScriptOptions,
    ): ScriptHandle {
        requireRuntime(runtime)
        val reply = JvmHostLink.request(
            HostSubjects.SCRIPT_LOAD,
            ServiceWire.encode(
                ScriptLoadRequest.serializer(),
                ScriptLoadRequest(name = name, source = source, autoLoad = options.autoLoad),
            ),
        )
        return ScriptHandle(ServiceWire.decode(ScriptLoadReply.serializer(), reply).handle)
    }

    override suspend fun loadResource(
        name: String,
        path: String,
        runtime: ScriptRuntime,
        options: ScriptOptions,
    ): ScriptHandle {
        val bytes = withContext(Dispatchers.IO) {
            JvmWorker.context?.classpath?.read(path)
        } ?: throw IllegalArgumentException("包内没有脚本资源：$path")
        return load(name, bytes.decodeToString(), runtime, options)
    }

    override suspend fun loadModule(name: String, source: String) {
        JvmHostLink.request(
            HostSubjects.SCRIPT_LOAD_MODULE,
            ServiceWire.encode(
                ScriptModuleRequest.serializer(),
                ScriptModuleRequest(name = name, source = source),
            ),
        )
    }

    override suspend fun list(): List<ScriptInfo> {
        val reply = JvmHostLink.request(HostSubjects.SCRIPT_LIST, ByteArray(0))
        return ServiceWire.decode(ScriptListReply.serializer(), reply).scripts
    }

    override suspend fun unload(handle: ScriptHandle) {
        JvmHostLink.request(
            HostSubjects.SCRIPT_UNLOAD,
            ServiceWire.encode(
                ScriptUnloadRequest.serializer(),
                ScriptUnloadRequest(handle.value),
            ),
        )
    }

    override suspend fun invoke(
        handle: ScriptHandle,
        function: String,
        args: JsonElement?,
    ): JsonElement? = withContext(Dispatchers.Default) {
        val argsText = args?.let { json.encodeToString(JsonElement.serializer(), it) }
        provider().invoke(owner(), handle.value, function, argsText)
            ?.takeIf { it.isNotEmpty() }
            ?.let { json.parseToJsonElement(it) }
    }

    override suspend fun registerMiddleware(handle: ScriptHandle, spec: ScriptMiddlewareSpec) {
        JvmHostLink.request(
            HostSubjects.SCRIPT_MIDDLEWARE_REGISTER,
            ServiceWire.encode(
                ScriptMiddlewareRequest.serializer(),
                ScriptMiddlewareRequest(handle.value, spec),
            ),
        )
    }

    override suspend fun unregisterMiddleware(handle: ScriptHandle) {
        JvmHostLink.request(
            HostSubjects.SCRIPT_MIDDLEWARE_UNREGISTER,
            ServiceWire.encode(
                ScriptMiddlewareRequest.serializer(),
                ScriptMiddlewareRequest(handle.value, null),
            ),
        )
    }

    override fun post(handle: ScriptHandle, target: String, channel: String, payload: JsonElement?) {
        val text = payload?.let { json.encodeToString(JsonElement.serializer(), it) } ?: "null"
        provider().post(owner(), handle.value, target, channel, text)
    }
}
