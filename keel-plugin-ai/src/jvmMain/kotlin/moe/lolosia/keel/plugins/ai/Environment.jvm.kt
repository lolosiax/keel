package moe.lolosia.keel.plugins.ai

/** JVM：进程环境变量由 Host 继承过来。 */
internal actual fun environmentVariable(name: String): String? = System.getenv(name)
