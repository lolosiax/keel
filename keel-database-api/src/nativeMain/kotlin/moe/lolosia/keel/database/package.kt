package moe.lolosia.keel.database

import kotlinx.cinterop.*
import moe.lolosia.keel.api.worker.PluginCapabilities
import moe.lolosia.keel.database.c.*

/** 最近一次构造的数据库；能力句柄变化（插件重新启用）时重建。 */
private var cachedDatabase: KeelDatabase? = null
private var cachedHandle: COpaquePointer? = null

actual fun currentDatabase(): Database? {
    val api = PluginCapabilities.databaseApi ?: return null
    val handle = PluginCapabilities.databaseHandle ?: return null
    if (cachedHandle == handle) return cachedDatabase

    val database = KeelDatabase(api.reinterpret<KeelDbApi>(), handle.reinterpret<KeelDbHandle>())
    cachedDatabase = database
    cachedHandle = handle
    return database
}

actual fun currentDialect(): String? = PluginCapabilities.databaseDialect

actual fun currentFeatures(): Set<String> = PluginCapabilities.databaseFeatures.toSet()
