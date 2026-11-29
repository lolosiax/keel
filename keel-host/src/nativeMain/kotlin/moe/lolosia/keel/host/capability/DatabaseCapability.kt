package moe.lolosia.keel.host.capability

import kotlinx.cinterop.*
import moe.lolosia.keel.abi.c.KEEL_ABI_VERSION
import moe.lolosia.keel.abi.c.KEEL_OK
import moe.lolosia.keel.abi.c.KeelCapabilityDescriptor
import moe.lolosia.keel.host.database.c.KEEL_DB_ABI_VERSION
import moe.lolosia.keel.host.database.c.KeelDbApi
import moe.lolosia.keel.host.database.c.KeelDbConfig
import moe.lolosia.keel.host.database.c.KeelDbHandle
import moe.lolosia.keel.host.database.c.KeelDbOption
import moe.lolosia.keel.host.database.c.KeelDbStats
import moe.lolosia.keel.host.plugin.NativeLibrary
import moe.lolosia.keel.host.plugin.hostAbi

/** `keel_capability_entry` 的签名：返回描述符指针。 */
private typealias CapabilityEntryFn = CFunction<() -> CPointer<KeelCapabilityDescriptor>?>

/** 连接池指标快照；字段与 `KeelDbStats` 一一对应。 */
internal data class DbPoolStats(
    val maxConnections: Int,
    val openConnections: Int,
    val inUse: Int,
    val totalConnections: Long,
    val reconnects: Long,
    val waitTimeouts: Long,
)

/**
 * 已 `open` 的 database 能力包。
 *
 * 持有库句柄、实例与函数表；[close] 只关闭能力，不卸载库（与插件同样保留在进程内）。
 */
internal class DatabaseCapability private constructor(
    @Suppress("unused") private val library: NativeLibrary,
    private val descriptor: CPointer<KeelCapabilityDescriptor>,
    val handle: COpaquePointer,
    val apiPointer: COpaquePointer,
) {

    fun close() {
        descriptor.pointed.close?.invoke(handle)
    }

    companion object {
        /**
         * `dlopen` → `keel_capability_entry` → ABI 校验 → `open`。
         *
         * @throws IllegalStateException 符号缺失、ABI 不匹配、open 失败
         */
        fun open(capability: InstalledCapability, settings: DatabaseSettings): DatabaseCapability {
            val manifest = capability.manifest
            val library = NativeLibrary(capability.libraryPath)
            val entryAddress = library.symbol(manifest.entry)
                ?: throw IllegalStateException(
                    "${capability.libraryPath} 未导出 ${manifest.entry}"
                )
            val entry = entryAddress.reinterpret<CapabilityEntryFn>()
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
            if (provides != "database") {
                throw IllegalStateException("${manifest.id} 声明的是 capability=$provides，不是 database")
            }

            val opened = openDatabaseCapability(descriptor, settings, manifest.id)
            val database = DatabaseCapability(library, descriptor, opened.first, opened.second)
            database.validateAbi(manifest.id)
            return database
        }
    }
}

/**
 * 读取 `KeelDbConfig` 并调用能力包的 `open`。
 *
 * 放在目标源集（`nativeCinteropMain`）里：KMP 元数据编译会把 cinterop 结构体的字段
 * 降级成不透明类型，这一层只做指针与字段访问。
 */
internal expect fun openDatabaseCapability(
    descriptor: CPointer<KeelCapabilityDescriptor>,
    settings: DatabaseSettings,
    manifestId: String,
): Pair<COpaquePointer, COpaquePointer>

/** 校验 `KeelDbApi` 的 ABI 版本与结构体大小；不匹配时关闭能力并抛错。 */
internal expect fun DatabaseCapability.validateAbi(manifestId: String)

/** 连接池指标；能力包未提供 `stats` 时返回 null。 */
internal expect fun DatabaseCapability.stats(): DbPoolStats?
