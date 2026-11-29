package moe.lolosia.keel.host.capability

import kotlinx.cinterop.toKString
import kotlinx.serialization.builtins.serializer
import moe.lolosia.keel.api.config.Config
import platform.posix.getenv

/**
 * Host 主线配置里的 `database` 段。
 *
 * 优先读 `application.yaml` 的 `database.*`；同名的环境变量（`KEEL_DB_*`）存在时覆盖，
 * 便于容器部署临时改连接。能力包与插件侧不受影响。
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

    /** 日志用 URL：保留 scheme / 用户 / 主机，遮掉密码。 */
    val displayUrl: String
        get() {
            val schemeEnd = url.indexOf("://")
            if (schemeEnd < 0) return url
            val rest = url.substring(schemeEnd + 3)
            val at = rest.indexOf('@')
            if (at < 0) return url
            val authority = rest.substring(0, at)
            val colon = authority.indexOf(':')
            if (colon < 0) return url
            return url.substring(0, schemeEnd + 3) +
                authority.substring(0, colon) + ":***" + rest.substring(at)
        }

    companion object {

        /** `application.yaml` 与环境变量都没有 `url` 时返回 null。 */
        fun fromConfig(config: Config?): DatabaseSettings? {
            val url = environment("KEEL_DB_URL") ?: config.readString("database.url") ?: return null
            return DatabaseSettings(
                url = url,
                username = environment("KEEL_DB_USER") ?: config.readString("database.username"),
                password = environment("KEEL_DB_PASSWORD") ?: config.readString("database.password"),
                maxConnections = environment("KEEL_DB_MAX_CONNECTIONS")?.toIntOrNull()
                    ?: config.readInt("database.max-connections")
                    ?: 8,
                connectTimeoutMs = environment("KEEL_DB_CONNECT_TIMEOUT_MS")?.toIntOrNull()
                    ?: config.readInt("database.connect-timeout-ms")
                    ?: 3000,
                capability = environment("KEEL_DB_CAPABILITY") ?: config.readString("database.capability"),
                sslMode = environment("KEEL_DB_SSLMODE") ?: config.readString("database.sslmode"),
            )
        }

        private fun Config?.readString(path: String): String? {
            val config = this ?: return null
            return try {
                config.read(String.serializer(), path).trim().takeIf { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }
        }

        private fun Config?.readInt(path: String): Int? {
            val config = this ?: return null
            return try {
                config.read(Int.serializer(), path)
            } catch (_: Exception) {
                null
            }
        }

        private fun environment(name: String): String? =
            getenv(name)?.toKString()?.trim()?.takeIf { it.isNotEmpty() }
    }
}
