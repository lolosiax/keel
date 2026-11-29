package moe.lolosia.keel.host

import kotlinx.cinterop.*
import moe.lolosia.keel.abi.c.keel_console_attach
import moe.lolosia.keel.abi.c.keel_console_available
import platform.posix.getenv
import platform.windows.DWORDVar
import platform.windows.GetConsoleMode
import platform.windows.GetStdHandle

internal actual fun consoleAvailable(): Boolean = keel_console_available() != 0

/** 重定向到文件 / 管道时 `GetConsoleMode` 失败，据此判断 stdout 不是终端。 */
internal actual fun consoleOutTerminal(): Boolean {
    val handle = GetStdHandle(KEEL_STD_OUTPUT_HANDLE) ?: return false
    memScoped {
        val mode = alloc<DWORDVar>()
        return GetConsoleMode(handle, mode.ptr) != 0
    }
}

internal actual fun prepareConsole(args: Array<String>) {
    if (args.contains("--no-console")) return

    val forced = args.contains("--console")
    val enabled = getenv("KEEL_CONSOLE")?.toKString()?.trim()
    if (!forced && enabled != "1") return

    if (keel_console_available() == 0) keel_console_attach()
}
