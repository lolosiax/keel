package moe.lolosia.keel.host

import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.log.LogLevel

/**
 * JVM 调试 Host 的日志级别配置。
 *
 * 只读 `KEEL_LOG_LEVEL`：调试回路不加载 `application.yaml`，模块级覆盖暂不支持。
 */
internal actual fun applyLogConfig(dataRoot: String) {
    val level = System.getenv("KEEL_LOG_LEVEL")?.trim()?.takeIf { it.isNotEmpty() }
        ?.let(LogLevel::parse) ?: return
    Log.configureLevel(level)
}
