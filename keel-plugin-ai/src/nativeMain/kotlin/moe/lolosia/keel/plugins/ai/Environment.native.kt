package moe.lolosia.keel.plugins.ai

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

/** POSIX：`getenv` 返回进程环境里的 C 字符串。 */
@OptIn(ExperimentalForeignApi::class)
internal actual fun environmentVariable(name: String): String? = getenv(name)?.toKString()
