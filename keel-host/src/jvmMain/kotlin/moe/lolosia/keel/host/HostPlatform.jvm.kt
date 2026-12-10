package moe.lolosia.keel.host

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

internal actual fun formatLocalTimestamp(): String =
    LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))

internal actual fun currentTimeMillis(): Long = System.currentTimeMillis()

internal actual fun currentWorkingDirectory(): String = System.getProperty("user.dir").orEmpty()

internal actual fun executablePath(): String =
    ProcessHandle.current().info().command().orElse("")

internal actual fun ansiSupported(): Boolean =
    System.console() != null && System.getenv("NO_COLOR") == null

internal actual fun consoleOutLine(line: String) {
    println(line)
}

internal actual fun consoleAvailable(): Boolean = true

internal actual fun consoleOutTerminal(): Boolean = System.console() != null

internal actual fun prepareConsole(args: Array<String>) = Unit

internal actual fun printStartupBanner() {
    val text = embeddedResource("host.txt")
    if (text != null) println(text) else println("keel host (JVM debug)")
}

internal actual fun inspectKeelPackage(path: String) {
    val file = File(path)
    println("inspect: ${file.absolutePath} exists=${file.exists()}")
}

internal actual fun resolveHostDirs(pluginsDir: String?, cacheDir: String?): HostDirs {
    val cwd = currentWorkingDirectory()
    val dataRoot = System.getenv("KEEL_DATA_HOME")
        ?.takeIf { it.isNotBlank() }
        ?: System.getenv("KEEL_HOME")?.takeIf { it.isNotBlank() }
        // 调试回路的运行期数据落在 build 下，避免污染工程目录
        ?: File(cwd, "build/keel-dev/runtime").absolutePath
    val cacheRoot = cacheDir?.takeIf { it.isNotBlank() }
        ?: System.getenv("KEEL_CACHE_HOME")?.takeIf { it.isNotBlank() }
        ?: File(dataRoot, "cache").absolutePath
    return HostDirs(File(dataRoot).absolutePath, File(cacheRoot).absolutePath)
}

internal actual fun loadPluginsFromCli(
    pluginsDir: String,
    cacheDir: String?,
    serveMillis: Long?,
    httpPort: Int?,
) {
    moe.lolosia.keel.host.jvm.runJvmHost(pluginsDir, cacheDir, serveMillis, httpPort)
}

internal actual fun embeddedResource(path: String): String? =
    JvmHostPlatform::class.java.getResourceAsStream("/$path")?.use {
        it.readBytes().decodeToString()
    }

internal actual fun hasEmbeddedPluginBundle(): Boolean = false

internal actual fun runEmbeddedPlugins(serveMillis: Long?, httpPort: Int?) {
    error("JVM 调试运行时没有单文件 bundle 模式")
}

internal actual fun runWatchdog(args: Array<String>) = Unit

internal actual fun startWatchdog(logDir: String?): ULong = 0uL

internal actual fun installCrashHandler(logDir: String?) {
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
        System.err.println("未捕获异常（${thread.name}）：")
        error.printStackTrace()
    }
}

internal actual fun registerCrashModule(name: String, libraryPath: String) = Unit

// —— 日志文件 ——

private var logFileDir: String? = null
private var logFileLock = Any()

internal actual fun startLogFile(dataRoot: String): String? {
    val dir = File(dataRoot, "logs")
    return runCatching {
        Files.createDirectories(dir.toPath())
        logFileDir = dir.absolutePath
        dir.absolutePath
    }.getOrNull()
}

internal actual fun appendLogFile(line: String) {
    val dir = logFileDir ?: return
    synchronized(logFileLock) {
        runCatching {
            val file = File(dir, "keel-${LocalDate.now()}.log")
            file.appendText(line + "\n")
        }
    }
}

// —— 本地日志唤醒登记 ——

private val localWakeChannels = mutableMapOf<Long, kotlinx.coroutines.channels.Channel<Unit>>()
private var nextWakeId: Long = 1

internal actual fun registerLocalLogWake(channel: kotlinx.coroutines.channels.Channel<Unit>): Long =
    synchronized(localWakeChannels) {
        val id = nextWakeId++
        localWakeChannels[id] = channel
        id
    }

internal actual fun unregisterLocalLogWake(subscriptionId: Long) {
    synchronized(localWakeChannels) { localWakeChannels.remove(subscriptionId) }
}

internal object JvmHostPlatform
