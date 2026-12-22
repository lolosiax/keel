package moe.lolosia.keel.gradle.plugin

/**
 * 单 exe 的 HTTP 入口配置。
 *
 * 单 exe 不再无条件监听 7191：默认 [enabled] = null（AUTO），只有加载的插件真正注册了
 * HTTP 路由 / 站点挂载，或插件在 `plugin.json` 声明 `"http": true` 时才会启动 HTTP。
 * 桌面应用（只开 WebView2 窗口、不需要端口）可以明确写 `enabled = false`。
 *
 * ```kotlin
 * keel {
 *     plugin {
 *         executable {
 *             http {
 *                 enabled = false     // 不需要端口；null = AUTO，true = 总是启动
 *                 port = 7192         // 需要固定端口的应用改这里；0 表示随机
 *                 host = "127.0.0.1"  // 桌面应用默认只绑本机
 *             }
 *         }
 *     }
 * }
 * ```
 *
 * 运行期仍可用 `--http=<端口>` / `--http=off`、`KEEL_HTTP_PORT`、`application.yaml` 的
 * `server.port` 覆盖；端口冲突时 Host 会分配新端口并写回 `application.yaml`。
 */
open class KeelHttpExtension {

    /** `null` = AUTO（看插件是否用到 HTTP）；`true` = 总是启动；`false` = 默认关闭。 */
    var enabled: Boolean? = null

    /** 首选端口；`0` 表示随机端口。 */
    var port: Int = 7191

    /** 监听地址；默认只绑本机。 */
    var host: String = "127.0.0.1"

    /** 写进 `bundle.json` 的模式：`auto` / `on` / `off`。 */
    fun mode(): String = when (enabled) {
        null -> "auto"
        true -> "on"
        false -> "off"
    }
}
