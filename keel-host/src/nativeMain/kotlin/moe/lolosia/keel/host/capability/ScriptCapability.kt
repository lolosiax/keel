package moe.lolosia.keel.host.capability

import kotlinx.cinterop.*
import moe.lolosia.keel.abi.c.KEEL_ABI_VERSION
import moe.lolosia.keel.abi.c.KeelCapabilityDescriptor
import moe.lolosia.keel.host.plugin.NativeLibrary

/**
 * 已 `open` 的脚本能力包（`provides: ["lua"]`）。
 *
 * 能力包按 owner 隔离脚本；Host 与插件共用同一个实例，Host 通过
 * `KeelHostApi.script_lua` 把函数表下发给插件。
 */
internal class ScriptCapability private constructor(
    @Suppress("unused") private val library: NativeLibrary,
    private val descriptor: CPointer<KeelCapabilityDescriptor>,
    val instance: COpaquePointer,
    val apiPointer: COpaquePointer,
) {

    /** 关闭能力；调用前必须先把 `KeelHostApi.script_lua` 清空。 */
    fun close() {
        descriptor.pointed.close?.invoke(instance)
    }

    companion object {
        /**
         * `dlopen` → `keel_capability_entry` → ABI 校验 → `open`。
         *
         * @throws IllegalStateException 符号缺失、ABI 不匹配、open 失败
         */
        fun open(capability: InstalledCapability): ScriptCapability {
            val manifest = capability.manifest
            val library = NativeLibrary(capability.libraryPath)
            val entryAddress = library.symbol(manifest.entry)
                ?: throw IllegalStateException(
                    "${capability.libraryPath} 未导出 ${manifest.entry}"
                )
            val entry = entryAddress.reinterpret<ScriptEntryFn>()
            val descriptor = entry.invoke()
                ?: throw IllegalStateException("${manifest.id} 的能力描述符为空")

            if (descriptor.pointed.abi_version != KEEL_ABI_VERSION) {
                throw IllegalStateException(
                    "${manifest.id} 的 ABI 版本是 ${descriptor.pointed.abi_version}，Host 支持 $KEEL_ABI_VERSION"
                )
            }
            if (descriptor.pointed.struct_size < sizeOf<KeelCapabilityDescriptor>().toUInt()) {
                throw IllegalStateException(
                    "${manifest.id} 的描述符过小：${descriptor.pointed.struct_size}"
                )
            }
            val provides = descriptor.pointed.provides?.toKString()
            if (provides != "lua") {
                throw IllegalStateException("${manifest.id} 声明的是 capability=$provides，不是 lua")
            }

            val opened = openScriptCapability(descriptor, manifest.id)
            val script = ScriptCapability(library, descriptor, opened.first, opened.second)
            script.validateAbi(manifest.id)
            return script
        }
    }
}

/** `keel_capability_entry` 的签名：返回描述符指针。 */
private typealias ScriptEntryFn = CFunction<() -> CPointer<KeelCapabilityDescriptor>?>

/**
 * 读取默认配额并调用能力包的 `open`。
 *
 * 只做指针与字段访问：KMP 元数据编译会把 cinterop 结构体降级成不透明类型。
 */
internal expect fun openScriptCapability(
    descriptor: CPointer<KeelCapabilityDescriptor>,
    manifestId: String,
): Pair<COpaquePointer, COpaquePointer>

/** 校验 `KeelScriptApi` 的 ABI 版本与结构体大小；不匹配时关闭能力并抛错。 */
internal expect fun ScriptCapability.validateAbi(manifestId: String)

/** 装载 / 替换脚本，返回新 handle。 */
internal expect fun ScriptCapability.loadScript(owner: String, name: String, source: String): ULong

/** 登记一个可被 `require` 的模块。 */
internal expect fun ScriptCapability.loadModule(owner: String, name: String, source: String)

/** 卸载脚本；在途调用继续用旧 generation 完成。 */
internal expect fun ScriptCapability.unloadScript(owner: String, handle: ULong)

/** owner 的脚本列表，原始 JSON 数组。 */
internal expect fun ScriptCapability.listScripts(owner: String): String?

/** 调用脚本函数；返回值 JSON，脚本返回 nil 时为 null。 */
internal expect fun ScriptCapability.invokeScript(
    owner: String,
    handle: ULong,
    function: String?,
    argsJson: String?,
): String?

/** 脚本 → 插件 / 其他插件；只写 outbox。 */
internal expect fun ScriptCapability.postScript(
    owner: String,
    handle: ULong,
    target: String,
    channel: String,
    payloadJson: String?,
)

/** 取走全部待转发消息（JSON 数组）。 */
internal expect fun ScriptCapability.pollOutbox(): String?

/** 取走全部脚本日志（JSON 数组）。 */
internal expect fun ScriptCapability.drainLogs(): String?

/** owner（null 表示全部）的调用统计（JSON 对象）。 */
internal expect fun ScriptCapability.stats(owner: String?): String?

/** 插件停用 / 卸载：撤销 owner 的全部脚本、模块、outbox 与日志。 */
internal expect fun ScriptCapability.unloadOwner(owner: String)
