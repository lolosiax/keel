package moe.lolosia.keel.plugins.hello

/** JVM 调试回路没有原生内存故障模拟；用普通异常代替。 */
internal actual fun crashRandomly(): Nothing =
    throw IllegalStateException("JVM 调试运行时没有原生内存故障模拟（/crash 仅用于 Native）")
