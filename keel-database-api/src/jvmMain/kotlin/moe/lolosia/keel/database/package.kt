package moe.lolosia.keel.database

import moe.lolosia.keel.abi.jvm.KeelDatabaseBridge
import moe.lolosia.keel.abi.jvm.KeelDatabaseProvider

/** 最近一次构造的数据库；Host 重新注册提供者时重建。 */
private var cachedDatabase: JdbcDatabase? = null
private var cachedProvider: KeelDatabaseProvider? = null

actual fun currentDatabase(): Database? {
    val provider = KeelDatabaseBridge.provider ?: return null
    if (cachedProvider === provider) return cachedDatabase

    val database = JdbcDatabase(provider)
    cachedDatabase = database
    cachedProvider = provider
    return database
}

actual fun currentDialect(): String? = KeelDatabaseBridge.provider?.dialect

actual fun currentFeatures(): Set<String> = KeelDatabaseBridge.provider?.features.orEmpty()
