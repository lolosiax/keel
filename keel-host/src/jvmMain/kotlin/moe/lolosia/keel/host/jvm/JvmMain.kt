package moe.lolosia.keel.host.jvm

import moe.lolosia.keel.host.HttpOption
import moe.lolosia.keel.host.parseHttpOption

/**
 * JVM 调试 Host 入口（`keelRunJvm` 使用）。
 *
 * 参数：
 * - `--dev-plugins <dir>`：开发清单目录；
 * - `--http=<port>`：HTTP 端口，默认 7191；
 * - `--serve`：常驻；`--serve-ms=<n>`：服务 n 毫秒后退出；都不给表示启动后立即退出。
 */
fun main(args: Array<String>) {
    var devPlugins: String? = null
    var http: HttpOption = HttpOption.Unspecified
    var serveMillis: Long? = null
    var index = 0
    while (index < args.size) {
        val arg = args[index]
        val httpOption = parseHttpOption(arg)
        when {
            arg == "--dev-plugins" -> {
                devPlugins = args.getOrNull(index + 1)
                index++
            }

            httpOption != null -> http = httpOption
            arg == "--serve" -> serveMillis = 0
            arg.startsWith("--serve-ms=") -> serveMillis = arg.substringAfter('=').toLongOrNull()
            else -> Unit
        }
        index++
    }

    val pluginsDir = devPlugins
    if (pluginsDir.isNullOrBlank()) {
        println("用法：keel-host-jvm --dev-plugins <目录> [--http=7191|off] [--serve | --serve-ms=<ms>]")
        return
    }
    runJvmHost(pluginsDir, null, serveMillis, http)
}
