package moe.lolosia.keel.host.capability

import kotlinx.cinterop.*
import moe.lolosia.keel.abi.c.KEEL_OK
import moe.lolosia.keel.abi.c.KeelCapabilityDescriptor
import moe.lolosia.keel.host.database.c.KEEL_DB_ABI_VERSION
import moe.lolosia.keel.host.database.c.KeelDbApi
import moe.lolosia.keel.host.database.c.KeelDbConfig
import moe.lolosia.keel.host.database.c.KeelDbHandle
import moe.lolosia.keel.host.database.c.KeelDbOption
import moe.lolosia.keel.host.database.c.KeelDbStats
import moe.lolosia.keel.host.plugin.hostAbi

/** 函数表指针；字段访问只放在目标源集，避开元数据编译的 cinterop 降级。 */
private val DatabaseCapability.api: KeelDbApi
    get() = apiPointer.reinterpret<KeelDbApi>().pointed

internal actual fun openDatabaseCapability(
    descriptor: CPointer<KeelCapabilityDescriptor>,
    settings: DatabaseSettings,
    manifestId: String,
): Pair<COpaquePointer, COpaquePointer> = memScoped {
    val config = alloc<KeelDbConfig>()
    config.struct_size = sizeOf<KeelDbConfig>().toUInt()
    config.url = settings.url.cstr.ptr
    config.username = settings.username?.cstr?.ptr
    config.password = settings.password?.cstr?.ptr
    config.max_connections = settings.maxConnections.toUInt()
    config.connect_timeout_ms = settings.connectTimeoutMs.toUInt()
    val optionEntries = settings.options.entries.toList()
    if (optionEntries.isEmpty()) {
        config.option_count = 0u
        config.options = null
    } else {
        val options = allocArray<KeelDbOption>(optionEntries.size)
        optionEntries.forEachIndexed { index, (key, value) ->
            options[index].key = key.cstr.ptr
            options[index].value = value.cstr.ptr
        }
        config.option_count = optionEntries.size.toUInt()
        config.options = options
    }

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

internal actual fun DatabaseCapability.validateAbi(manifestId: String) {
    val api = api
    if (api.abi_version != KEEL_DB_ABI_VERSION) {
        close()
        throw IllegalStateException(
            "$manifestId 的 db ABI 版本是 ${api.abi_version}，Host 支持 $KEEL_DB_ABI_VERSION"
        )
    }
    if (api.struct_size < sizeOf<KeelDbApi>().toUInt()) {
        close()
        throw IllegalStateException("$manifestId 的 db 函数表过小：${api.struct_size}")
    }
}

internal actual fun DatabaseCapability.stats(): DbPoolStats? = memScoped {
    val out = alloc<KeelDbStats>()
    out.size = sizeOf<KeelDbStats>().toUInt()
    val stats = api.stats ?: return@memScoped null
    if (stats(handle.reinterpret<KeelDbHandle>(), out.ptr) != KEEL_OK) return@memScoped null
    DbPoolStats(
        maxConnections = out.max_connections.toInt(),
        openConnections = out.open_connections.toInt(),
        inUse = out.in_use.toInt(),
        totalConnections = out.total_connections.toLong(),
        reconnects = out.reconnects.toLong(),
        waitTimeouts = out.wait_timeouts.toLong(),
    )
}
