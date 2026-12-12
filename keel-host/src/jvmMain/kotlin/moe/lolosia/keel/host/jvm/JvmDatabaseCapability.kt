package moe.lolosia.keel.host.jvm

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties
import com.charleskorn.kaml.Yaml
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import moe.lolosia.keel.abi.jvm.KeelDatabaseBridge
import moe.lolosia.keel.abi.jvm.KeelDatabaseProvider
import moe.lolosia.keel.host.HostDirs

/**
 * JVM 调试回路的数据库能力。
 *
 * 把 Host 主线配置里的 `database.url` 映射成 JDBC，再注册到 parent-first 的
 * [KeelDatabaseBridge]；插件的 `keel-database-api` 因此能直接拿到同一份连接来源。
 *
 * URL 约定与 Native 能力包一致：`sqlite://<path>`、`mariadb://user:pass@host:port/db`
 * （也接受 `mysql://` 与裸 `host:port/db`）。
 */
internal object JvmDatabaseCapability {

    /** @return true 表示 JDBC 能力已就绪；`requires: ["database"]` 的插件据此决定能否启用 */
    fun install(dirs: HostDirs): Boolean {
        val settings = DatabaseConfig.load(File(dirs.dataRoot, "application.yaml"))
        if (settings == null) {
            println("[database] 未配置 database.url / KEEL_DB_URL，跳过 JDBC 能力")
            return false
        }
        val driver = when (settings.scheme) {
            "sqlite" -> "org.sqlite.JDBC"
            "mysql", "mariadb" -> "org.mariadb.jdbc.Driver"
            else -> {
                println("[database] scheme=${settings.scheme} 没有 JVM 实现，跳过")
                return false
            }
        }
        runCatching { Class.forName(driver) }.onFailure {
            println("[database] 驱动 $driver 加载失败：${it.message}")
            return false
        }
        KeelDatabaseBridge.provider = JdbcProvider(settings)
        println("[database] JDBC 能力已启用：${settings.displayUrl}")
        return true
    }
}

/** `application.yaml` 的 `database` 段；环境变量优先。 */
private data class DatabaseConfig(
    val url: String,
    val username: String?,
    val password: String?,
    val connectTimeoutMs: Int,
) {
    val scheme: String get() = url.substringBefore("://", "").lowercase()

    /** 日志用 URL：遮掉 authority 里的密码。 */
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
            return url.substring(0, schemeEnd + 3) + authority.substring(0, colon) + ":***" + rest.substring(at)
        }

    companion object {

        fun load(file: File): DatabaseConfig? {
            val root = if (file.isFile) {
                runCatching { Yaml.default.decodeFromString(JsonElement.serializer(), file.readText()) }
                    .getOrNull() as? JsonObject
            } else {
                null
            }
            val database = root?.get("database") as? JsonObject
            val url = environment("KEEL_DB_URL") ?: database?.string("url") ?: return null
            return DatabaseConfig(
                url = url,
                username = environment("KEEL_DB_USER") ?: database?.string("username"),
                password = environment("KEEL_DB_PASSWORD") ?: database?.string("password"),
                connectTimeoutMs = environment("KEEL_DB_CONNECT_TIMEOUT_MS")?.toIntOrNull()
                    ?: database?.int("connect-timeout-ms")
                    ?: 3000,
            )
        }

        private fun JsonObject.string(key: String): String? =
            (get(key) as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }

        private fun JsonObject.int(key: String): Int? =
            (get(key) as? JsonPrimitive)?.content?.trim()?.toIntOrNull()

        private fun environment(name: String): String? =
            System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }
    }
}

private class JdbcProvider(private val settings: DatabaseConfig) : KeelDatabaseProvider {

    override val dialect: String = when (settings.scheme) {
        "sqlite" -> "sqlite"
        "mysql", "mariadb" -> "mariadb"
        else -> settings.scheme
    }

    override val features: Set<String> = emptySet()

    override fun connection(): Connection {
        val connection = if (dialect == "sqlite") {
            DriverManager.getConnection("jdbc:sqlite:${sqlitePath(settings.url)}")
        } else {
            val parts = parseMariaUrl(settings.url)
            val user = settings.username ?: parts.user
            val password = settings.password ?: parts.password
            val properties = Properties().apply {
                user?.let { put("user", it) }
                password?.let { put("password", it) }
                put("connectTimeout", settings.connectTimeoutMs.toString())
            }
            val database = parts.database?.let { "/$it" }.orEmpty()
            DriverManager.getConnection("jdbc:mariadb://${parts.host}:${parts.port}$database", properties)
        }
        if (dialect == "sqlite") {
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout = ${settings.connectTimeoutMs}")
                statement.execute("PRAGMA journal_mode=WAL")
                statement.execute("PRAGMA foreign_keys=ON")
            }
        }
        return connection
    }

    /** 与 Native 能力包一致：`sqlite:///abs`、`sqlite://rel`；Windows 上 `/C:/` 去掉前导斜杠。 */
    private fun sqlitePath(url: String): String {
        val path = when {
            url.startsWith("sqlite://") -> url.substring(9)
            url.startsWith("sqlite:") -> url.substring(7)
            else -> url
        }
        val os = System.getProperty("os.name").lowercase()
        return if (os.contains("win") && path.length > 2 && path[0] == '/' && path[2] == ':') {
            path.substring(1)
        } else {
            path
        }
    }

    private class MariaParts(
        val user: String?,
        val password: String?,
        val host: String,
        val port: Int,
        val database: String?,
    )

    /** 解析 `user:pass@host:port/db`；显式配置字段优先于 URL。 */
    private fun parseMariaUrl(url: String): MariaParts {
        val authorityAndDb = url.substringAfter("://", url)
        val slash = authorityAndDb.indexOf('/')
        val authority = if (slash < 0) authorityAndDb else authorityAndDb.substring(0, slash)
        val database = if (slash < 0) null else authorityAndDb.substring(slash + 1).takeIf { it.isNotEmpty() }

        val at = authority.lastIndexOf('@')
        val credentials = if (at < 0) null else authority.substring(0, at)
        val hostPort = if (at < 0) authority else authority.substring(at + 1)
        val colon = credentials?.indexOf(':') ?: -1
        val user = when {
            credentials == null -> null
            colon < 0 -> credentials
            else -> credentials.substring(0, colon)
        }
        val password = if (credentials == null || colon < 0) null else credentials.substring(colon + 1)

        val hostColon = hostPort.lastIndexOf(':')
        val host = if (hostColon < 0) hostPort else hostPort.substring(0, hostColon)
        val port = if (hostColon < 0) 3306 else hostPort.substring(hostColon + 1).toIntOrNull() ?: 3306
        return MariaParts(user, password, host, port, database)
    }
}
