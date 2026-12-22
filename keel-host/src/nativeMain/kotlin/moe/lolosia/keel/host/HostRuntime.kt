package moe.lolosia.keel.host

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking
import moe.lolosia.keel.abi.c.keel_shutdown_requested
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.debug.Debug
import moe.lolosia.keel.host.capability.HostCapabilities
import moe.lolosia.keel.host.config.HostConfigs
import moe.lolosia.keel.host.console.ConsolePrompt
import moe.lolosia.keel.host.console.HostConsole
import moe.lolosia.keel.host.outbound.HostOutbound
import moe.lolosia.keel.host.plugin.HostPlugins
import moe.lolosia.keel.host.plugin.HostPump
import moe.lolosia.keel.host.script.ScriptHost
import moe.lolosia.keel.host.sse.HostSse

/**
 * Host 运行期：HTTP 入口、控制台、事件循环与优雅停机。
 *
 * 插件扫描、加载与启动由 `Plugins.kt` 负责；这里只接管「跑起来之后」的事情，
 * 每轮循环先取 stdin 的命令（非阻塞），再阻塞式消费一次事件泵。
 */
internal object HostRuntime {

    fun run(serveMillis: Long?, listen: HttpListen?) {
        // 中断标志由 HostBootstrap 在启动时就装好；这里只轮询
        // 有 HTTP 但没有显式 serve 选项时常驻，否则服务一启动就退出
        val effectiveServe = serveMillis ?: if (listen != null) 0L else null
        listen?.let {
            startHttp(it)
            // Ktor 的 native 网络层启动时会安装自己的 SIGINT / SIGTERM 处理器，
            // 覆盖启动阶段装的那个；这里重装回来，`systemd stop` / Ctrl+C 才能走优雅停机。
            HostBootstrap.installShutdownHook()
        }

        if (effectiveServe != null) HostConsole.start()
        // 插件、HTTP 与控制台都已就绪；HTTP 的连接绑定在 HostHttp.start 里已经等到
        HostBootstrap.logStartupComplete()

        if (effectiveServe != null) {
            val deadline =
                if (effectiveServe == 0L) null else TimeSource.Monotonic.markNow() + effectiveServe.milliseconds
            var nextDatabaseStats = TimeSource.Monotonic.markNow() + 60.seconds
            var nextMetrics = TimeSource.Monotonic.markNow() + 2.seconds
            while (deadline == null || !deadline.hasPassedNow()) {
                if (keel_shutdown_requested() != 0) {
                    Log.info("interrupt received", tag = "Server")
                    break
                }
                if (HostConsole.shouldStop) {
                    Log.info("stop requested", tag = "Server")
                    break
                }
                if (nextDatabaseStats.hasPassedNow()) {
                    nextDatabaseStats = TimeSource.Monotonic.markNow() + 60.seconds
                    HostCapabilities.databaseStats()?.let { stats ->
                        Log.info(
                            "database pool: ${stats.openConnections}/${stats.maxConnections} open," +
                                " ${stats.inUse} in use, total=${stats.totalConnections}," +
                                " reconnects=${stats.reconnects}, waitTimeouts=${stats.waitTimeouts}",
                            tag = "Database",
                        )
                    }
                }
                if (nextMetrics.hasPassedNow()) {
                    nextMetrics = TimeSource.Monotonic.markNow() + 2.seconds
                    // 空闲时也要推进时间序列，保证 dashboard 的曲线时间轴连续
                    runBlocking { HostMetrics.tick() }
                    if (HostSse.hasConnections()) {
                        val snapshot = runBlocking { HostMetrics.snapshot() }
                        HostSse.broadcastAsync(
                            event = "metric",
                            data = HostMetrics.toJson(snapshot),
                            toUserId = null,
                        )
                    }
                }
                HostConsole.poll()
                // 调试通道要靠这轮循环推进：接 IDE、收断点表、清掉挂起的命令
                Debug.poll()
                // 脚本 outbox / 日志按 100ms 间隔 drain，空闲时只是一次时间判断
                ScriptHost.drain()
                HostPump.serve()
            }
            // 先关提示符：之后的停机日志不该再补 `> `，屏幕底部也不该留一个空提示
            ConsolePrompt.disable()
            Log.info("serve finished", tag = "Server")
        }

        HostHttp.stop()

        Log.info("shutdown", tag = "Server")
        // 先把积压的日志消费掉；停用期间 PluginRuntime.shutdown 仍会继续 serve，
        // 让插件 onDisable 里的日志 / 配置 / 存储 / 服务调用拿到应答。
        HostPump.drain()
        HostPlugins.shutdownAll()
        HostPump.drain()
        HostOutbound.shutdown()
    }

    /**
     * 启动 HTTP：首选端口被占用时自动换一个可用端口（显式指定端口除外），
     * 并把实际端口写回 `application.yaml` / `http-endpoint.json`。
     *
     * 绑定失败只记录错误、不拖垮进程：桌面应用的窗口插件在 HTTP 之前就已启用，
     * 端口冲突不该让整个应用退出。
     */
    private fun startHttp(listen: HttpListen) {
        val pingPluginId = HostPlugins.enabled().firstOrNull()?.pluginId
        val preferredFree = HostHttp.canBind(listen.host, listen.port)
        val startPort = when {
            preferredFree -> listen.port
            listen.strict -> {
                Log.error("HTTP 端口 ${listen.host}:${listen.port} 已被占用", tag = "Http")
                return
            }

            else -> {
                Log.warn("HTTP 端口 ${listen.port} 已被占用，自动分配新端口", tag = "Http")
                0
            }
        }
        val actualPort = try {
            HostHttp.start(startPort, listen.host, pingPluginId)
        } catch (e: Throwable) {
            Log.error("HTTP 启动失败（$listen.host:$startPort）：${e.message}", tag = "Http")
            return
        }
        if (listen.persist) HostConfigs.setServerPort(actualPort)
        HostConfigs.writeHttpEndpoint(listen.host, actualPort)
    }
}
