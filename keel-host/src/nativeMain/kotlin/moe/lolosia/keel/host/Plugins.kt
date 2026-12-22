package moe.lolosia.keel.host

import kotlinx.cinterop.toKString
import moe.lolosia.keel.abi.c.KEEL_SUBJECT_PING
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.debug.Debug
import moe.lolosia.keel.classpath.EmptyClasspath
import moe.lolosia.keel.host.build.BuildInfo
import moe.lolosia.keel.host.classpath.HostClasspath
import moe.lolosia.keel.host.config.HostConfigs
import moe.lolosia.keel.host.plugin.BundleHttpConfig
import moe.lolosia.keel.host.plugin.HostPlugins
import moe.lolosia.keel.host.plugin.HostPump
import moe.lolosia.keel.host.plugin.HostRequestBodies
import moe.lolosia.keel.host.plugin.PluginBundle
import moe.lolosia.keel.host.plugin.mkdirs
import moe.lolosia.keel.host.res.HostSites
import moe.lolosia.keel.host.route.HostRoutes
import platform.posix.getenv

/**
 * `--plugins <dir> [cacheDir] [--http=<port>] [--serve | --serve-ms=<n>]`：
 * 扫描目录、校验 `.keel`、解出动态库并启动插件。
 *
 * 插件清单与启停状态由 [HostPlugins] 持有，控制台命令与应用生命周期共用同一份；
 * 这里只负责启动阶段的日志、体检与把运行期交给 `HostRuntime`。
 */
internal actual fun loadPluginsFromCli(
    pluginsDir: String,
    cacheDir: String?,
    serveMillis: Long?,
    http: HttpOption,
) {
    startHost(
        pluginsDir = pluginsDir,
        dirs = resolveHostDirs(pluginsDir, cacheDir),
        bundle = null,
        serveMillis = serveMillis,
        http = http,
    )
}

/**
 * 当前可执行文件是否内嵌了插件 bundle。
 */
internal actual fun hasEmbeddedPluginBundle(): Boolean =
    moe.lolosia.keel.classpath.hasEmbeddedPluginBundle(executablePath())

/**
 * 加载可执行文件内嵌的 bundle 并交给运行期。
 *
 * `dataRoot` 默认是可执行文件所在目录（`KEEL_DATA_HOME` / `KEEL_HOME` 可重定向），
 * 不可写时回退到用户目录；外部 `plugins/` 始终参与扫描，可覆盖同 id 的内嵌包。
 */
internal actual fun runEmbeddedPlugins(serveMillis: Long?, http: HttpOption) {
    val executable = executablePath()
    val bundle = PluginBundle.openEmbedded(executable)
    if (bundle == null) {
        Log.warn("可执行文件里没有可用的内嵌 bundle：$executable", tag = "Loader")
        return
    }
    val dirs = resolveHostDirs(pluginsDir = null, cacheDir = null)
    val pluginsDir = "${dirs.dataRoot}/plugins"
    // 外部覆盖目录可能还不存在：先建出来，免得扫描出一条「目录不存在」的假失败
    mkdirs(pluginsDir)
    startHost(
        pluginsDir = pluginsDir,
        dirs = dirs,
        bundle = bundle,
        serveMillis = serveMillis,
        http = http,
    )
}

/**
 * 启动 Host：初始化注册表、加载插件、体检，然后把事件循环交给 `HostRuntime`。
 *
 * @param bundle 内嵌 bundle；为 null 时只扫描磁盘插件目录
 * @param serveMillis null 表示不常驻（`--once`）；0 表示一直服务；其它值表示服务时长
 */
private fun startHost(
    pluginsDir: String,
    dirs: HostDirs,
    bundle: PluginBundle?,
    serveMillis: Long?,
    http: HttpOption,
) {
    val dir = pluginsDir.trimEnd('/', '\\')

    // 调试会话：IDE 通过 KEEL_DEBUG_PORT 告诉我们要连的端口。
    // 只做 bind + listen，accept 放在事件循环里非阻塞地做。
    attachDebugAgent()

    // 尽早接管 Ctrl+C，启动阶段的中断也走优雅停机
    HostBootstrap.installShutdownHook()

    val host = HostClasspath(EmptyClasspath)
    HostPlugins.init(host, dirs.dataRoot, dirs.cacheRoot, dir)
    HostRequestBodies.init(dirs.cacheRoot)
    val result = HostPlugins.loadAll(bundle)

    Log.debug(
        "roots: data=${dirs.dataRoot} cache=${dirs.cacheRoot} plugins=$dir",
        tag = "Loader",
    )
    Log.info("loaded ${result.loaded.size} plugin(s)", tag = "Loader")

    // 最小请求 / 应答回路：确认每个插件都能收到事件并按 correlation 回包
    HostPlugins.enabled().forEach { entry ->
        val ok = HostPump.requestPlugin(entry.pluginId, KEEL_SUBJECT_PING.toULong())
        if (ok) {
            Log.debug("ping ${entry.id} ok", tag = "Loader")
        } else {
            Log.warn("ping ${entry.id} 未响应", tag = "Loader")
        }
    }

    HostPump.drain()

    val failureCount = result.failed.size + HostPlugins.startFailures
    if (failureCount > 0) {
        Log.warn("failed ($failureCount):", tag = "Loader")
        result.failed.forEach { failure ->
            val id = failure.pluginId?.let { "$it " }.orEmpty()
            Log.warn("  $id${failure.keelPath}: ${failure.reason}", tag = "Loader")
        }
    } else {
        Log.debug("failed: 0", tag = "Loader")
    }

    // 运行期交给 HostRuntime：HTTP 入口、控制台、事件循环、停机
    HostRuntime.run(serveMillis, resolveHttp(http, bundle))
}

/**
 * 解析出的 HTTP 监听方案；[HostRuntime] 用它启动 Ktor。
 *
 * @property port 首选端口；`0` 表示由系统分配
 * @property host 监听地址
 * @property strict 端口显式来自命令行 / 环境变量：被占用时直接报错，不自动换端口
 * @property persist 把实际端口回写 `application.yaml` 的 `server.port`
 */
internal class HttpListen(
    val port: Int,
    val host: String,
    val strict: Boolean,
    val persist: Boolean,
)

/**
 * 决定是否启动 HTTP 与监听端口，优先级从高到低：
 *
 * 1. 命令行 `--http=<端口>` / `--http=off` / `--no-http`（显式，端口被占用时报错）
 * 2. 环境变量 `KEEL_HTTP_PORT=<端口>|off`（显式）
 * 3. `application.yaml` 的 `server.port`（`<端口>|off`）
 * 4. 插件声明需要端口（`plugin.json` 的 `"http": true`）—— 绕过 bundle 的关闭 / AUTO 默认
 * 5. bundle 的 `http` 配置：`on` 总是启动；`auto` 仅当插件注册了路由 / 站点挂载时启动；`off` 关闭
 * 6. 其余情况（含 `--plugins` 模式未指定端口）不启动
 *
 * 非显式来源（3/4/5）遇到端口被占用时由 [HostRuntime] 自动换端口并回写配置。
 */
private fun resolveHttp(explicit: HttpOption, bundle: PluginBundle?): HttpListen? {
    val defaultHost = bundle?.http?.host?.takeIf { it.isNotBlank() }
        ?: if (bundle != null) DEFAULT_BUNDLE_HOST else DEFAULT_CLI_HOST
    val host = HostConfigs.serverHost() ?: defaultHost

    // 1. 命令行
    when (explicit) {
        HttpOption.Off -> return disableHttp("--http=off")
        is HttpOption.Port -> return HttpListen(explicit.port, host, strict = true, persist = false)
        HttpOption.Unspecified -> Unit
    }

    // 2. 环境变量
    getenv("KEEL_HTTP_PORT")?.toKString()?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
        if (raw.equals("off", ignoreCase = true)) return disableHttp("KEEL_HTTP_PORT=off")
        val port = raw.toIntOrNull()?.takeIf { it in 0..65535 }
        if (port != null) return HttpListen(port, host, strict = true, persist = false)
        Log.warn("忽略无效的 KEEL_HTTP_PORT=$raw（需要 0..65535 或 off）", tag = "Loader")
    }

    // 3. 程序配置文件 application.yaml
    HostConfigs.serverPortSpec()?.let { raw ->
        if (raw.equals("off", ignoreCase = true)) return disableHttp("application.yaml server.port=off")
        val port = raw.toIntOrNull()?.takeIf { it in 0..65535 }
        if (port != null) return HttpListen(port, host, strict = false, persist = true)
        Log.warn("忽略无效的 application.yaml server.port=$raw（需要 0..65535 或 off）", tag = "Loader")
    }

    // 4. 插件声明需要端口：绕过 bundle 的默认关闭 / AUTO
    if (requiresHttp()) {
        val port = bundle?.http?.port ?: FALLBACK_HTTP_PORT
        Log.info("插件声明需要 HTTP（plugin.json: http=true），启用 HTTP 入口（首选端口 $port）", tag = "Loader")
        return HttpListen(port, host, strict = false, persist = true)
    }

    // 5. bundle 默认配置
    val bundleHttp = bundle?.http ?: return null
    return when (bundleHttp.mode.lowercase()) {
        BundleHttpConfig.MODE_ON -> HttpListen(bundleHttp.port, host, strict = false, persist = true)
        BundleHttpConfig.MODE_AUTO ->
            if (hasHttpSurfaces()) HttpListen(bundleHttp.port, host, strict = false, persist = true) else null

        else -> null
    }
}

/** 是否有插件声明需要 HTTP（`plugin.json` 的 `"http": true`）。 */
private fun requiresHttp(): Boolean = HostPlugins.enabled().any { it.loaded.manifest.http }

/** 插件是否真的注册了 HTTP 能力（路由 / WebSocket 路由 / 站点挂载 / 根跳转）。 */
private fun hasHttpSurfaces(): Boolean = HostRoutes.hasAny() || HostSites.hasAny()

/** 显式关闭 HTTP；仍有插件声明需要时给出告警（显式配置优先）。 */
private fun disableHttp(source: String): HttpListen? {
    if (requiresHttp()) {
        Log.warn("HTTP 已被显式关闭（$source），但仍有插件声明需要 HTTP（plugin.json: http=true）", tag = "Loader")
    }
    return null
}

/**
 * `KEEL_DEBUG_PORT` 存在时把本 Host 接上 IDE 的调试通道。
 *
 * 模块 id 取 Gradle 的工程名（位置表首行也是它），buildId 取启动横幅里的同一份。
 */
private fun attachDebugAgent() {
    val port = Debug.requestedPort() ?: return
    Debug.attach(port, "keel-host", BuildInfo.BUILD_ID)
}

/** 内嵌 bundle 未声明监听地址时的默认值：桌面应用默认只绑本机。 */
private const val DEFAULT_BUNDLE_HOST = "127.0.0.1"

/** `--plugins` 模式没有 bundle 配置，沿用旧行为绑定全部网卡。 */
private const val DEFAULT_CLI_HOST = "0.0.0.0"

/** 没有 bundle 端口配置时的回落端口。 */
private const val FALLBACK_HTTP_PORT = 7191
