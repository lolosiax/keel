package moe.lolosia.keel.api.worker

import kotlinx.cinterop.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import moe.lolosia.keel.abi.c.KEEL_OK
import moe.lolosia.keel.abi.c.KeelScriptApi
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.scripts.*
import moe.lolosia.keel.api.service.ServiceWire

/**
 * 插件侧的 [Scripts] 实现。
 *
 * - 装载 / 列举 / 卸载 / 中间件声明走 Host：Host 校验 owner、维护中间件表；
 * - [invoke] 直接调用共享的 C 函数表，切到 `compute` 线程，避免阻塞 Worker 事件泵；
 * - [post] 只写 C outbox，不等待。
 */
internal object PluginScripts : Scripts {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun owner(): String =
        PluginWorker.pluginContext?.metadata?.id
            ?: throw IllegalStateException("插件上下文尚未就绪")

    private fun requireApi(runtime: ScriptRuntime): KeelScriptApi {
        if (runtime != ScriptRuntime.LUA) {
            throw UnsupportedOperationException("当前只有 Lua 脚本运行时：$runtime")
        }
        val pointer = PluginCapabilities.scriptLua
            ?: throw IllegalStateException(
                "Host 未安装 lua 脚本能力包；请安装 provides=lua 的能力，并在 plugin.json.requires 声明 lua"
            )
        return pointer.reinterpret<KeelScriptApi>().pointed
    }

    private fun requireInstance(api: KeelScriptApi): COpaquePointer =
        api.instance ?: throw IllegalStateException("脚本函数表没有实例指针")

    override suspend fun load(
        name: String,
        source: String,
        runtime: ScriptRuntime,
        options: ScriptOptions,
    ): ScriptHandle {
        requireApi(runtime)
        val reply = callHostAsync(
            HostSubjects.SCRIPT_LOAD.toULong(),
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
        val bytes = withContext(NativeDispatchers.worker) {
            PluginWorker.pluginContext?.classpath?.read(path)
        } ?: throw IllegalArgumentException("包内没有脚本资源：$path")
        return load(name, bytes.decodeToString(), runtime, options)
    }

    override suspend fun loadModule(name: String, source: String) {
        callHostAsync(
            HostSubjects.SCRIPT_LOAD_MODULE.toULong(),
            ServiceWire.encode(
                ScriptModuleRequest.serializer(),
                ScriptModuleRequest(name = name, source = source),
            ),
        )
    }

    override suspend fun list(): List<ScriptInfo> {
        val reply = callHostAsync(HostSubjects.SCRIPT_LIST.toULong(), ByteArray(0))
        return ServiceWire.decode(ScriptListReply.serializer(), reply).scripts
    }

    override suspend fun unload(handle: ScriptHandle) {
        callHostAsync(
            HostSubjects.SCRIPT_UNLOAD.toULong(),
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
    ): JsonElement? = withContext(NativeDispatchers.compute) {
        val api = requireApi(ScriptRuntime.LUA)
        val instance = requireInstance(api)
        val argsText = args?.let { json.encodeToString(JsonElement.serializer(), it) }
        val argsBytes = argsText?.encodeToByteArray()
        val text = memScoped {
            val out = alloc<CPointerVar<ByteVar>>()
            val len = alloc<UIntVar>()
            val status = api.invoke!!.invoke(
                instance,
                owner().cstr.ptr,
                handle.value.toULong(),
                function.cstr.ptr,
                argsText?.cstr?.ptr,
                (argsBytes?.size ?: 0).toUInt(),
                out.ptr,
                len.ptr,
            )
            val result = out.value?.toKString()
            if (out.value != null) api.free_result?.invoke(out.value)
            if (status != KEEL_OK.toInt()) {
                throw IllegalStateException(
                    "调用脚本失败：status=$status${if (result.isNullOrEmpty()) "" else "：$result"}"
                )
            }
            result
        }
        text?.takeIf { it.isNotEmpty() }?.let { json.parseToJsonElement(it) }
    }

    override suspend fun registerMiddleware(handle: ScriptHandle, spec: ScriptMiddlewareSpec) {
        callHostAsync(
            HostSubjects.SCRIPT_MIDDLEWARE_REGISTER.toULong(),
            ServiceWire.encode(
                ScriptMiddlewareRequest.serializer(),
                ScriptMiddlewareRequest(handle.value, spec),
            ),
        )
    }

    override suspend fun unregisterMiddleware(handle: ScriptHandle) {
        callHostAsync(
            HostSubjects.SCRIPT_MIDDLEWARE_UNREGISTER.toULong(),
            ServiceWire.encode(
                ScriptMiddlewareRequest.serializer(),
                ScriptMiddlewareRequest(handle.value, null),
            ),
        )
    }

    override fun post(handle: ScriptHandle, target: String, channel: String, payload: JsonElement?) {
        val api = requireApi(ScriptRuntime.LUA)
        val instance = requireInstance(api)
        val text = payload?.let { json.encodeToString(JsonElement.serializer(), it) } ?: "null"
        val status = memScoped {
            api.post!!.invoke(
                instance,
                owner().cstr.ptr,
                handle.value.toULong(),
                target.cstr.ptr,
                channel.cstr.ptr,
                text.cstr.ptr,
                text.encodeToByteArray().size.toUInt(),
            )
        }
        if (status != KEEL_OK.toInt()) {
            throw IllegalStateException("脚本消息投递失败：status=$status")
        }
    }
}
