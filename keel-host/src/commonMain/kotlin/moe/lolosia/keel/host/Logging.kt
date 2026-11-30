package moe.lolosia.keel.host

import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.log.LogLevel

/**
 * 安装 Host 日志出口与历史来源。
 *
 * Host 与 Launcher 各自在进程入口调用一次；必须在输出第一条日志（横幅）之前。
 * 默认级别为 `INFO`，随后由 `application.yaml` 的 `log.*` 覆盖。
 */
fun installHostLogging() {
    Log.install(HostLogSink)
    Log.installHistory(HostLogSource)
    Log.configureLevel(LogLevel.INFO)
}
