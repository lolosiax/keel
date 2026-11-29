package moe.lolosia.keel.host

import moe.lolosia.keel.host.console.ConsolePrompt

internal actual fun consoleOutLine(line: String) = ConsolePrompt.writeLine(line)
