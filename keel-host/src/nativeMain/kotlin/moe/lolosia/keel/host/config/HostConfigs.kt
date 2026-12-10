package moe.lolosia.keel.host.config

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.config.*
import moe.lolosia.keel.api.log.LogLevel
import moe.lolosia.keel.host.plugin.HostPluginIds
import moe.lolosia.keel.host.plugin.mkdirs

/**
 * Host 侧配置文件注册表。
 *
 * 目录布局（相对 Host 的持久化根 `dataRoot`）：
 * ```
 * application.yaml
 * config/plugins/<plugin-id>.yaml
 * ```
 *
 * 插件只经 `ConfigReadRequest` / `ConfigWriteRequest` 访问；Host 是唯一写文件的一方，
 * 因此所有读写都在事件泵线程上串行完成，不需要额外加锁。
 */
internal object HostConfigs {

    private var workDir: String = "."

    private var mainline: YamlConfig? = null

    /** manifest id → 文件级 Config；停用插件时丢弃缓存，下次启动重新读盘。 */
    private val configs = mutableMapOf<String, YamlConfig>()

    fun init(dir: String) {
        val root = dir.trimEnd('/', '\\').ifEmpty { "." }
        if (workDir == root && mainline != null) return
        workDir = root
        mainline = YamlConfig("$workDir/application.yaml")
        mkdirs("$workDir/config/plugins")
    }

    /** 主线 `application.yaml`；[init] 之前或没有文件时返回 null。 */
    fun mainlineConfig(): Config? = mainline

    /** 插件停用 / 卸载：丢掉内存态，文件保留。 */
    fun release(pluginId: ULong) {
        val name = HostPluginIds.nameOf(pluginId) ?: return
        configs.remove(name)
    }

    /**
     * 主线 `application.yaml` 的 `server.port`；没配或不是整数时返回 null。
     *
     * 只在启动阶段读一次，用于决定 HTTP 绑定端口。
     */
    fun serverPort(): Int? {
        val config = mainline ?: return null
        return try {
            config.read(Int.serializer(), "server.port")
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 插件权重：`server.plugin-priority`，越靠前权重越高。
     *
     * 用于 `/` 跳转目标的仲裁与同路径站点挂载的选择；缺失或格式错误时返回空表。
     */
    fun pluginPriority(): List<String> {
        val config = mainline ?: return emptyList()
        return try {
            config.read(ListSerializer(String.serializer()), "server.plugin-priority")
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** `server.root-redirect`：`GET /` 的 302 目标；没配时返回 null。 */
    fun rootRedirect(): String? {
        val config = mainline ?: return null
        return try {
            config.read(String.serializer(), "server.root-redirect").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 日志归档容量：`log.archive.maxRecords` / `log.archive.maxMemoryBytes`。
     *
     * 任一项缺失或不是正数时返回 null，沿用 [moe.lolosia.keel.host.LogArchive] 的默认值。
     */
    fun logArchiveLimits(): Pair<Int, Long>? {
        val config = mainline ?: return null
        val records = runCatching {
            config.read(Int.serializer(), "log.archive.maxRecords")
        }.getOrNull() ?: return null
        val bytes = runCatching {
            config.read(Long.serializer(), "log.archive.maxMemoryBytes")
        }.getOrNull() ?: return null
        if (records <= 0 || bytes <= 0) return null
        return records to bytes
    }

    /**
     * 日志级别：`log.level` + `log.levels.<module>`。
     *
     * 两项都没有时返回 null，沿用 Host 的默认 `INFO`；级别名未知时忽略该项。
     */
    fun logSettings(): LogSettings? {
        val config = mainline ?: return null
        val level = runCatching {
            config.read(String.serializer(), "log.level")
        }.getOrNull()?.let(LogLevel::parse)
        val modules = runCatching {
            config.read(MapSerializer(String.serializer(), String.serializer()), "log.levels")
        }.getOrNull().orEmpty()
            .mapNotNull { (name, value) -> LogLevel.parse(value)?.let { name to it } }
            .toMap()
        if (level == null && modules.isEmpty()) return null
        return LogSettings(level ?: LogLevel.INFO, modules)
    }

    fun read(pluginId: ULong, request: ConfigReadRequest): ConfigReadReply {
        val config = configFor(pluginId, request.scope)
        return try {
            val element = config.read(JsonElement.serializer(), request.path)
            ConfigReadReply(
                found = true,
                value = Json.encodeToString(JsonElement.serializer(), element),
            )
        } catch (e: NoSuchElementException) {
            ConfigReadReply(found = false)
        }
    }

    fun write(pluginId: ULong, request: ConfigWriteRequest): ConfigDocReply {
        val config = configFor(pluginId, request.scope)
        config.write(JsonElement.serializer(), Json.parseToJsonElement(request.value), request.path)
        Log.info(
            "配置写入：${request.scope.name.lowercase()} " +
                "path=${request.path.ifEmpty { "<root>" }}",
            tag = "Config",
        )
        return ConfigDocReply(
            Json.encodeToString(
                JsonElement.serializer(),
                config.read(JsonElement.serializer(), ""),
            )
        )
    }

    private fun configFor(pluginId: ULong, scope: ConfigScope): YamlConfig = when (scope) {
        ConfigScope.MAIN -> mainline ?: error("HostConfigs 尚未初始化")
        ConfigScope.PLUGIN -> {
            val name = HostPluginIds.nameOf(pluginId) ?: error("插件 $pluginId 没有登记配置文件名")
            configs.getOrPut(name) { YamlConfig("$workDir/config/plugins/$name.yaml") }
        }
    }
}

/** `application.yaml` 的日志级别配置。 */
internal data class LogSettings(
    val level: LogLevel,
    val modules: Map<String, LogLevel>,
)
