package moe.lolosia.keel.host.capability

import kotlinx.cinterop.*
import moe.lolosia.keel.abi.c.KEEL_OK
import moe.lolosia.keel.abi.c.KEEL_SCRIPT_ABI_VERSION
import moe.lolosia.keel.abi.c.KeelCapabilityDescriptor
import moe.lolosia.keel.abi.c.KeelScriptApi
import moe.lolosia.keel.abi.c.KeelScriptConfig
import moe.lolosia.keel.host.plugin.hostAbi

/** 函数表指针；字段访问只放在目标源集，避开元数据编译的 cinterop 降级。 */
private val ScriptCapability.api: KeelScriptApi
    get() = apiPointer.reinterpret<KeelScriptApi>().pointed

/** 默认配额与能力包内的默认值一致；后续可由 application.yaml 覆盖。 */
private const val DEFAULT_MAX_SCRIPT_BYTES = 262144u
private const val DEFAULT_MAX_MODULES = 64u
private const val DEFAULT_MAX_STATE_BYTES = 8388608u
private const val DEFAULT_MAX_CALL_MILLIS = 5u
private const val DEFAULT_MAX_OUTBOX = 1024u

internal actual fun openScriptCapability(
    descriptor: CPointer<KeelCapabilityDescriptor>,
    manifestId: String,
): Pair<COpaquePointer, COpaquePointer> = memScoped {
    val config = alloc<KeelScriptConfig>()
    config.struct_size = sizeOf<KeelScriptConfig>().toUInt()
    config.max_script_bytes = DEFAULT_MAX_SCRIPT_BYTES
    config.max_modules = DEFAULT_MAX_MODULES
    config.max_state_bytes = DEFAULT_MAX_STATE_BYTES
    config.max_call_millis = DEFAULT_MAX_CALL_MILLIS
    config.max_outbox = DEFAULT_MAX_OUTBOX

    val instanceOut = alloc<COpaquePointerVar>()
    val apiOut = alloc<COpaquePointerVar>()
    val status = descriptor.pointed.open!!(
        hostAbi,
        config.ptr,
        config.struct_size,
        instanceOut.ptr,
        apiOut.ptr,
    )
    if (status != KEEL_OK) {
        throw IllegalStateException("$manifestId 打开失败：status=$status")
    }
    (instanceOut.value ?: throw IllegalStateException("$manifestId 未返回实例")) to
        (apiOut.value ?: throw IllegalStateException("$manifestId 未返回函数表"))
}

internal actual fun ScriptCapability.validateAbi(manifestId: String) {
    val api = api
    if (api.abi_version != KEEL_SCRIPT_ABI_VERSION) {
        close()
        throw IllegalStateException(
            "$manifestId 的 script ABI 版本是 ${api.abi_version}，Host 支持 $KEEL_SCRIPT_ABI_VERSION"
        )
    }
    if (api.struct_size < sizeOf<KeelScriptApi>().toUInt()) {
        close()
        throw IllegalStateException("$manifestId 的 script 函数表过小：${api.struct_size}")
    }
    if (api.load_script == null || api.invoke == null || api.unload_owner == null) {
        close()
        throw IllegalStateException("$manifestId 的 script 函数表缺少必需入口")
    }
}

/** 取出 C 侧分配的 JSON 并用 `free_result` 归还；失败状态转成异常。 */
private fun ScriptCapability.consumeJson(
    what: String,
    status: Int,
    out: CPointerVar<ByteVar>?,
): String? {
    val pointer = out?.value
    val text = pointer?.toKString()
    if (pointer != null) api.free_result?.invoke(pointer)
    if (status != KEEL_OK.toInt()) {
        throw IllegalStateException("$what 失败：status=$status${if (text.isNullOrEmpty()) "" else "：$text"}")
    }
    return text
}

internal actual fun ScriptCapability.loadScript(
    owner: String,
    name: String,
    source: String,
): ULong = memScoped {
    val bytes = source.encodeToByteArray()
    val out = alloc<ULongVar>()
    val status = api.load_script!!.invoke(
        instance,
        owner.cstr.ptr,
        name.cstr.ptr,
        source.cstr.ptr,
        bytes.size.toUInt(),
        out.ptr,
    )
    if (status != KEEL_OK.toInt()) throw IllegalStateException("装载脚本 $name 失败：status=$status")
    out.value
}

internal actual fun ScriptCapability.loadModule(owner: String, name: String, source: String) = memScoped {
    val bytes = source.encodeToByteArray()
    val status = api.load_module!!.invoke(
        instance,
        owner.cstr.ptr,
        name.cstr.ptr,
        source.cstr.ptr,
        bytes.size.toUInt(),
    )
    if (status != KEEL_OK.toInt()) throw IllegalStateException("登记模块 $name 失败：status=$status")
}

internal actual fun ScriptCapability.unloadScript(owner: String, handle: ULong) = memScoped {
    val status = api.unload_script!!.invoke(instance, owner.cstr.ptr, handle)
    if (status != KEEL_OK.toInt()) throw IllegalStateException("卸载脚本 $handle 失败：status=$status")
}

internal actual fun ScriptCapability.listScripts(owner: String): String? = memScoped {
    val out = alloc<CPointerVar<ByteVar>>()
    val len = alloc<UIntVar>()
    val status = api.list_scripts!!.invoke(instance, owner.cstr.ptr, out.ptr, len.ptr)
    consumeJson("列举脚本", status, out)
}

internal actual fun ScriptCapability.invokeScript(
    owner: String,
    handle: ULong,
    function: String?,
    argsJson: String?,
): String? = memScoped {
    val out = alloc<CPointerVar<ByteVar>>()
    val len = alloc<UIntVar>()
    val argsBytes = argsJson?.encodeToByteArray()
    val status = api.invoke!!.invoke(
        instance,
        owner.cstr.ptr,
        handle,
        function?.cstr?.ptr,
        argsJson?.cstr?.ptr,
        (argsBytes?.size ?: 0).toUInt(),
        out.ptr,
        len.ptr,
    )
    consumeJson("调用脚本", status, out)
}

internal actual fun ScriptCapability.postScript(
    owner: String,
    handle: ULong,
    target: String,
    channel: String,
    payloadJson: String?,
) = memScoped {
    val bytes = payloadJson?.encodeToByteArray()
    val status = api.post!!.invoke(
        instance,
        owner.cstr.ptr,
        handle,
        target.cstr.ptr,
        channel.cstr.ptr,
        payloadJson?.cstr?.ptr,
        (bytes?.size ?: 0).toUInt(),
    )
    if (status != KEEL_OK.toInt()) throw IllegalStateException("脚本消息投递失败：status=$status")
}

internal actual fun ScriptCapability.pollOutbox(): String? = memScoped {
    val out = alloc<CPointerVar<ByteVar>>()
    val len = alloc<UIntVar>()
    val status = api.poll_outbox!!.invoke(instance, out.ptr, len.ptr)
    consumeJson("取出脚本消息", status, out)
}

internal actual fun ScriptCapability.drainLogs(): String? = memScoped {
    val out = alloc<CPointerVar<ByteVar>>()
    val len = alloc<UIntVar>()
    val status = api.drain_logs!!.invoke(instance, out.ptr, len.ptr)
    consumeJson("取出脚本日志", status, out)
}

internal actual fun ScriptCapability.stats(owner: String?): String? = memScoped {
    val out = alloc<CPointerVar<ByteVar>>()
    val len = alloc<UIntVar>()
    val status = api.stats!!.invoke(instance, owner?.cstr?.ptr, out.ptr, len.ptr)
    consumeJson("脚本统计", status, out)
}

internal actual fun ScriptCapability.unloadOwner(owner: String) = memScoped {
    val status = api.unload_owner!!.invoke(instance, owner.cstr.ptr)
    if (status != KEEL_OK.toInt()) throw IllegalStateException("撤销 $owner 的脚本失败：status=$status")
}
