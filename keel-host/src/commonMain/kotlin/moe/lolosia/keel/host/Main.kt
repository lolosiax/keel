package moe.lolosia.keel.host

import moe.lolosia.keel.api.Log
import moe.lolosia.keel.host.build.BuildInfo

/**
 * 启动横幅与构建信息。放在看门狗/插件加载之前，保证 `keel` 徽标是第一屏内容。
 */
internal expect fun printStartupBanner()

/**
 * `--inspect <path>` 诊断入口：读取 `.keel` 的 manifest 与 `resources/`，
 * 并验证卸载后读取立即失效。仅用于开发期验证，不影响正常启动。
 */
internal expect fun inspectKeelPackage(path: String)

/**
 * 解析本次启动的 [HostDirs]。
 *
 * `dataRoot`：`KEEL_DATA_HOME`（兼容旧的 `KEEL_HOME`）→ 程序目录 → 用户数据目录
 * `<userData>/<app-id>`；`cacheRoot`：`KEEL_CACHE_HOME` → `--plugins` 的缓存位置参数
 * → `<dataRoot>/.cache` → 用户缓存目录 `<userCache>/<app-id>`。
 *
 * 程序目录在 `--plugins` 模式下是启动工作目录（`keelRun` 的 `build/keel-run`），
 * 在单文件模式下是可执行文件所在目录。
 *
 * @param pluginsDir `--plugins` 的插件目录；null 表示单文件 bundle 模式
 * @param cacheDir `--plugins` 的第二个位置参数；null 表示按默认规则推导
 */
internal expect fun resolveHostDirs(pluginsDir: String?, cacheDir: String?): HostDirs

/** `--http` 的解析结果：未指定 / 显式关闭 / 指定端口。 */
internal sealed interface HttpOption {
    data object Unspecified : HttpOption
    data object Off : HttpOption
    data class Port(val port: Int) : HttpOption
}

/**
 * 解析 `--http=<端口>` / `--http=off` / `--no-http`；不是 HTTP 选项时返回 null。
 *
 * @throws IllegalStateException 取值不是 `0..65535` 的端口号或 `off`
 */
internal fun parseHttpOption(arg: String): HttpOption? = when {
    arg == "--no-http" -> HttpOption.Off
    arg.startsWith("--http=") -> {
        val raw = arg.substringAfter('=').trim()
        if (raw.equals("off", ignoreCase = true)) {
            HttpOption.Off
        } else {
            val port = raw.toIntOrNull()
            if (port == null || port !in 0..65535) {
                error("--http 需要端口号（0..65535）或 off：$arg")
            }
            HttpOption.Port(port)
        }
    }

    else -> null
}

/**
 * `--plugins <dir> [cacheDir] [--once] [--http=<port>] [--serve-ms=<n>]`：
 * 扫描目录下的 `.keel`，校验后解出动态库并启动插件。
 *
 * 启动是「投 START、等 COMPLETE」，Host 线程从不进入插件运行时。
 * 默认常驻（事件循环），`--once` 表示启动、体检后立即退出；
 * `--http=<端口>` 同时启动 Ktor，`--http=off` / `--no-http` 显式关闭。
 *
 * @param serveMillis null 表示不常驻（`--once`）；0 表示一直服务；其它值表示服务时长
 */
internal expect fun loadPluginsFromCli(
    pluginsDir: String,
    cacheDir: String?,
    serveMillis: Long?,
    http: HttpOption,
)

/** 读取当前可执行文件内嵌 classpath 中的资源；未嵌入时返回 null。 */
internal expect fun embeddedResource(path: String): String?

/** 当前可执行文件是否内嵌了插件 bundle（单文件发行版）。 */
internal expect fun hasEmbeddedPluginBundle(): Boolean

/**
 * 加载可执行文件内嵌的 bundle 并运行。
 *
 * 外部 `plugins/` 仍然参与扫描，可覆盖同 id 的内嵌包；
 * 参数语义与 `--plugins` 一致，null 表示不常驻。
 */
internal expect fun runEmbeddedPlugins(serveMillis: Long?, http: HttpOption)

/** 读取 `application.yaml` 的 `log.*` 并应用；在安装日志出口之后调用。 */
internal expect fun applyLogConfig(dataRoot: String)

/**
 * Host 入口。
 *
 * 启动顺序：`--watchdog`（看门狗进程，不加载插件）→ 文件日志 → 日志出口 →
 * 看门狗子进程 → 崩溃处理器 → 参数分发。
 */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "--watchdog") {
        runWatchdog(args)
        return
    }

    val dirs = resolveHostDirs(pluginsDirArgument(args), cacheDirArgument(args))
    val logDir = startLogFile(dirs.dataRoot)
    // 桌面应用可能需要附着 / 新建控制台；必须在安装日志出口之前
    prepareConsole(args)
    installHostLogging()
    applyLogConfig(dirs.dataRoot)

    // --inspect 是一次性诊断，不值得为它常驻一个看门狗进程
    if (args.firstOrNull() != "--inspect") {
        // 横幅先于看门狗、插件加载等日志
        printStartupBanner()
        val watchdog = startWatchdog(logDir)
        if (watchdog != 0uL) {
            Log.debug("watchdog started (pid=$watchdog)", tag = "Bootstrap")
        } else {
            Log.warn("watchdog 启动失败：崩溃时不会生成报告", tag = "Bootstrap")
        }
        installCrashHandler(logDir)
    }

    when (args.firstOrNull()) {
        "--inspect" -> {
            if (args.size < 2) {
                println("用法：keel-host --inspect <.keel 路径>")
                return
            }
            inspectKeelPackage(args[1])
            return
        }

        "--plugins" -> {
            if (args.size < 2) {
                println(
                    "用法：keel-host --plugins <插件目录> [缓存目录] " +
                        "[--once] [--http=<端口>|off] [--serve-ms=<毫秒>]"
                )
                return
            }
            val dir = args[1]
            var cache: String? = null
            var once = false
            var serveMillis: Long? = null
            var http: HttpOption = HttpOption.Unspecified
            args.drop(2).forEach { arg ->
                val httpOption = parseHttpOption(arg)
                when {
                    httpOption != null -> http = httpOption
                    arg == "--once" -> once = true
                    arg == "--serve" -> serveMillis = 0L
                    arg.startsWith("--serve-ms=") ->
                        serveMillis = arg.substringAfter('=').toLongOrNull()
                            ?: error("--serve-ms 需要毫秒数：$arg")

                    arg == "--console" || arg == "--no-console" -> {
                        // 控制台开关由 prepareConsole 处理
                    }

                    cache == null -> cache = arg
                    else -> error("无法识别的参数：$arg")
                }
            }
            // 默认常驻；--once 才「启动、体检后退出」
            val effectiveServe = serveMillis ?: if (once) null else 0L
            loadPluginsFromCli(dir, cache, effectiveServe, http)
            return
        }
    }

    // 单文件发行版：没有子命令时直接跑内嵌插件；--once / --serve-ms / --http 与 --plugins 同义
    if (hasEmbeddedPluginBundle()) {
        val options = parseRunOptions(args)
        val effectiveServe = options.serveMillis ?: if (options.once) null else 0L
        runEmbeddedPlugins(effectiveServe, options.http)
        return
    }

    Log.info("keel host ${BuildInfo.BUILD_ID}")
    Log.info("embedded host.txt: ${embeddedResource("host.txt")}")
    if (args.isNotEmpty()) {
        println(
            "用法：keel-host [--plugins <插件目录> | --inspect <.keel 路径>]\n" +
                "      [--once] [--http=<端口>|off | --no-http] [--serve-ms=<毫秒>]"
        )
    }
}

/** `--plugins <dir>` 的目录参数；没有该子命令时返回 null（单文件模式）。 */
private fun pluginsDirArgument(args: Array<String>): String? {
    val index = args.indexOf("--plugins")
    return if (index >= 0) args.getOrNull(index + 1) else null
}

/** `--plugins <dir> [cacheDir]` 的可选缓存位置参数；命令行选项都以 `--` 开头。 */
private fun cacheDirArgument(args: Array<String>): String? {
    val index = args.indexOf("--plugins")
    if (index < 0) return null
    return args.drop(index + 2).firstOrNull { !it.startsWith("--") }
}

/** 常驻 / HTTP 相关命令行选项；`--plugins` 与内嵌 bundle 共用同一套解析。 */
private class RunOptions(
    val once: Boolean,
    val serveMillis: Long?,
    val http: HttpOption,
)

/**
 * 解析 `--once` / `--serve` / `--serve-ms=` / `--http=` / `--no-http`。
 *
 * @throws IllegalStateException 出现无法识别的参数或取值非法
 */
private fun parseRunOptions(args: Array<String>): RunOptions {
    var once = false
    var serveMillis: Long? = null
    var http: HttpOption = HttpOption.Unspecified
    args.forEach { arg ->
        val httpOption = parseHttpOption(arg)
        when {
            httpOption != null -> http = httpOption
            arg == "--once" -> once = true
            arg == "--serve" -> serveMillis = 0L
            arg.startsWith("--serve-ms=") ->
                serveMillis = arg.substringAfter('=').toLongOrNull()
                    ?: error("--serve-ms 需要毫秒数：$arg")

            arg == "--console" || arg == "--no-console" -> {
                // 控制台开关由 prepareConsole 处理
            }

            else -> error("无法识别的参数：$arg")
        }
    }
    return RunOptions(once, serveMillis, http)
}
