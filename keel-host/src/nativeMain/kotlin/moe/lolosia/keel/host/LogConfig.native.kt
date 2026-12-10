package moe.lolosia.keel.host

import kotlinx.cinterop.toKString
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.log.LogLevel
import moe.lolosia.keel.host.config.HostConfigs
import platform.posix.getenv

/**
 * 应用日志级别配置。
 *
 * 优先级：`KEEL_LOG_LEVEL` 环境变量 > `application.yaml` 的 `log.level`。
 * 模块级覆盖只来自 `log.levels.<tag>`；未配置时沿用 Host 的默认 `INFO`。
 */
internal actual fun applyLogConfig(dataRoot: String) {
    HostConfigs.init(dataRoot)
    val settings = HostConfigs.logSettings()
    val envLevel = getenv("KEEL_LOG_LEVEL")?.toKString()?.trim()?.let(LogLevel::parse)
    val level = envLevel ?: settings?.level ?: return
    Log.configureLevel(level, settings?.modules.orEmpty())
}
