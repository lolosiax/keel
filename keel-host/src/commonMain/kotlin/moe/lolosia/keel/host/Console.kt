package moe.lolosia.keel.host

/**
 * 控制台可用性与「桌面应用」启动时的附着。
 *
 * 构建期只决定 PE 子系统（`keelPlugin.executable.console`）；运行期再按
 * `--console` / `--no-console` / `KEEL_CONSOLE` 决定是否要控制台。
 */
internal expect fun consoleAvailable(): Boolean

/**
 * stdout 是否是交互式终端。
 *
 * 管道 / 重定向到文件时返回 false：此时 [consoleAvailable] 仍为 true（日志照写），
 * 但不能往输出里掺 `> ` 提示符。提示符只看 stdin 是否终端是不够的——
 * 常见场景就是「在终端里跑，但把 stdout 转存到日志文件」。
 */
internal expect fun consoleOutTerminal(): Boolean

/**
 * 启动前准备控制台。
 *
 * `--no-console` 优先；`--console` 或 `KEEL_CONSOLE=1` 时附着到父进程控制台，
 * 失败则新建。Linux 上没有 GUI 子系统概念，只有「是不是终端」。
 */
internal expect fun prepareConsole(args: Array<String>)
