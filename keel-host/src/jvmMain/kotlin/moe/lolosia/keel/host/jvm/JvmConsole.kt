package moe.lolosia.keel.host.jvm

import java.io.BufferedReader
import java.io.InputStreamReader
import moe.lolosia.keel.host.build.BuildInfo

/**
 * JVM 调试 Host 的 stdin 控制台。
 *
 * 与 Native 的 `HostConsole` 对齐的是命令形态（`help` / `stop` / `plugins`），
 * JVM 侧额外提供 `reload <id>`：丢弃插件 ClassLoader 后按原来源重新加载。
 * 非交互模式（管道 / 重定向）同样可用；读线程遇到 EOF 自行退出，不影响 Host。
 */
internal class JvmConsole(
    private val host: JvmHost,
    private val onStop: () -> Unit,
) {

    private val interactive: Boolean = System.console() != null

    fun start() {
        Thread({ loop() }, "keel-console").apply {
            isDaemon = true
            start()
        }
    }

    private fun loop() {
        val reader = BufferedReader(InputStreamReader(System.`in`))
        prompt()
        while (true) {
            val line = runCatching { reader.readLine() }.getOrNull() ?: return
            val text = line.trim()
            if (text.isNotEmpty()) runCatching { dispatch(text) }
                .onFailure { host.warn("命令执行失败：${it.message}") }
            prompt()
        }
    }

    private fun prompt() {
        if (!interactive) return
        print("> ")
        System.out.flush()
    }

    private fun dispatch(line: String) {
        val parts = line.split(WHITESPACE).filter { it.isNotEmpty() }
        val label = parts.first().lowercase()
        val args = parts.drop(1)
        when (label) {
            "help", "?" -> help()
            "stop", "shutdown", "exit", "quit" -> {
                host.info("收到 stop 命令，正在停止")
                onStop()
            }

            "plugins", "plugin", "pl" -> plugins(args)
            "reload", "rl" -> reload(args)
            "version", "ver" -> println("${BuildInfo.BUILD_ID} (Kotlin ${BuildInfo.KOTLIN_VERSION})")
            else -> host.info("未知命令：$label（help 查看可用命令）")
        }
    }

    private fun help() {
        println(
            """
            可用命令：
              help | ?                显示本帮助
              plugins list            列出已加载插件
              plugins info <id>       查看插件详情
              reload <id>             整包热重载插件（丢弃 ClassLoader）
              version                 显示 Host 版本
              stop | shutdown | exit  优雅停机
            """.trimIndent(),
        )
    }

    private fun reload(args: List<String>) {
        val id = args.firstOrNull()?.takeIf { it.isNotBlank() }
        if (id == null) {
            host.info("用法：reload <插件 id>")
            return
        }
        host.reloadPlugin(id)
    }

    private fun plugins(args: List<String>) {
        val sub = args.firstOrNull()?.lowercase() ?: "list"
        when (sub) {
            "list" -> {
                val plugins = host.plugins.values.sortedBy { it.manifest.id }
                if (plugins.isEmpty()) {
                    println("（没有已加载的插件）")
                    return
                }
                plugins.forEach { plugin ->
                    println(
                        "${plugin.manifest.id} ${plugin.manifest.version} " +
                            "module=${plugin.moduleId} routes=${plugin.routes.size}",
                    )
                }
            }

            "info" -> {
                val id = args.getOrNull(1)
                val plugin = host.plugins.values.firstOrNull { it.manifest.id == id }
                if (plugin == null) {
                    host.info("插件不存在：${id ?: "(未指定 id)"}")
                    return
                }
                val manifest = plugin.manifest
                println(
                    """
                    id        : ${manifest.id}
                    name      : ${manifest.name}
                    version   : ${manifest.version}
                    module    : ${plugin.moduleId}
                    entry     : ${manifest.entry}
                    mainClass : ${manifest.mainClass ?: "-"}
                    provides  : ${manifest.provides.joinToString().ifEmpty { "-" }}
                    requires  : ${manifest.requires.joinToString().ifEmpty { "-" }}
                    routes    : ${plugin.routes.size}
                    dataDir   : ${plugin.dataDir}
                    """.trimIndent(),
                )
            }

            else -> host.info("plugins 子命令：list | info <id>")
        }
    }

    private companion object {
        private val WHITESPACE = Regex("\\s+")
    }
}
