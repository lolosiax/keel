package moe.lolosia.keel.host.capability

import kotlinx.cinterop.toKString
import platform.posix.getenv

/**
 * Host 主线配置里的 `database` 段。
 *
 * M0 先读环境变量（`KEEL_DB_URL` / `KEEL_DB_USER` / `KEEL_DB_PASSWORD` /
 * `KEEL_DB_MAX_CONNECTIONS` / `KEEL_DB_CONNECT_TIMEOUT_MS` / `KEEL_DB_CAPABILITY` /
 * `KEEL_DB_SSLMODE`）；`Config` 运行时落地后改为读 `application.yaml`，能力包与插件侧不受影响。
 */
internal class DatabaseSettings(
    val url: String,
    val username: String?,
    val password: String?,
    val maxConnections: Int,
    val connectTimeoutMs: Int,
    val capability: String?,
    val sslMode: String?,
) {

    /** 解析 scheme 后下发给能力包的驱动私有配置。 */
    val options: Map<String, String>
        get() = buildMap {
            sslMode?.takeIf { it.isNotBlank() }?.let { put("sslmode", it) }
        }

    /** `mysql://` → `mysql`；没有 scheme 时为空串。 */
    val scheme: String get() = url.substringBefore("://", "").lowercase()

    companion object {

        /** 没有配置 `KEEL_DB_URL` 时返回 null。 */
        fun fromEnvironment(): DatabaseSettings? {
            val url = environment("KEEL_DB_URL") ?: return null
            return DatabaseSettings(
                url = url,
                username = environment("KEEL_DB_USER"),
                password = environment("KEEL_DB_PASSWORD"),
                maxConnections = environment("KEEL_DB_MAX_CONNECTIONS")?.toIntOrNull() ?: 8,
                connectTimeoutMs = environment("KEEL_DB_CONNECT_TIMEOUT_MS")?.toIntOrNull() ?: 3000,
                capability = environment("KEEL_DB_CAPABILITY"),
                sslMode = environment("KEEL_DB_SSLMODE"),
            )
        }

        private fun environment(name: String): String? =
            getenv(name)?.toKString()?.trim()?.takeIf { it.isNotEmpty() }
    }
}
