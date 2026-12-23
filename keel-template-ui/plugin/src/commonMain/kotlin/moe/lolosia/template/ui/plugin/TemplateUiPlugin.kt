package moe.lolosia.template.ui.plugin

import kotlinx.coroutines.launch
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.Plugin
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.annotation.KeelPluginMain
import moe.lolosia.keel.api.ui.HostUiTransport
import moe.lolosia.keel.ui.KeelUiClient
import moe.lolosia.keel.ui.LocalUiTransport
import moe.lolosia.keel.ui.UiPage
import moe.lolosia.keel.ui.UiRpcRouter
import moe.lolosia.template.ui.api.TemplateEchoReply
import moe.lolosia.template.ui.api.TemplateEchoRequest
import moe.lolosia.template.ui.api.TemplateState
import moe.lolosia.template.ui.api.TemplateUiApi
import moe.lolosia.template.ui.api.TemplateUiDispatcher
import moe.lolosia.template.ui.api.TemplateUiProxy

/**
 * keel-ui 公共功能的配置测试插件。
 *
 * - 实现共享契约 [TemplateUiApi]，注册 KSP 生成的 `TemplateUiApiUiDispatcher`；
 * - 启动时用 [LocalUiTransport] 走一遍“页面代理 → 路由 → 分发器 → 实现”的完整链路；
 * - 声明页面元信息 [PAGE]，供后续通用 WebView 壳读取。
 */
@KeelPluginMain
class TemplateUiPlugin : Plugin {

    private lateinit var context: PluginContext
    private lateinit var router: UiRpcRouter
    private var count: Int = 0

    private val service = object : TemplateUiApi {
        override suspend fun state(): TemplateState =
            TemplateState(title = "Template UI", count = count)

        override suspend fun echo(request: TemplateEchoRequest): TemplateEchoReply {
            count += 1
            return TemplateEchoReply(message = request.message, length = request.message.length)
        }

        override suspend fun ping(): String = "pong"

        override suspend fun reset() {
            count = 0
        }
    }

    override fun onLoad(context: PluginContext) {
        this.context = context
        // Host 聚合注册表：登记页面元信息，供通用 WebView 壳渲染侧边栏。
        context.ui.register(PAGE)
        // 本插件 UI RPC：由 Host 的 UI_CALL 转发到这里的生成分发器。
        context.ui.provide(TemplateUiDispatcher(service))
        // 保留一个本地 router 仅用于无 WebView 的启动自检。
        router = UiRpcRouter(context.metadata.id)
        router.register(TemplateUiDispatcher(service))
        Log.info(
            "UI 已注册：apis=template page=${PAGE.id} entry=${PAGE.entry}",
        )
    }

    override fun onEnable() {
        // 无 WebView 也能验证生成代理 / 分发器的完整往返；真实页面走同一个 Proxy。
        context.scope.launch {
            runCatching {
                val pages = context.ui.pages()
                Log.info("Host UI 页面：${pages.joinToString { "${it.pluginId}/${it.page.id}" }}")
                val proxy = TemplateUiProxy(
                    KeelUiClient(
                        transport = LocalUiTransport(router),
                        pluginId = context.metadata.id,
                    ),
                )
                val before = proxy.state()
                val reply = proxy.echo(TemplateEchoRequest("hello keel-ui"))
                val ping = proxy.ping()
                proxy.reset()
                val after = proxy.state()
                Log.info(
                    "UI RPC 自检：before=$before echo=${reply.message}/${reply.length} " +
                        "ping=$ping after=$after",
                )

                // 再走一次 Host 路由：模拟 WebView 壳插件经 UI_CALL → Host → 本插件 Worker 分发。
                val routedProxy = TemplateUiProxy(
                    KeelUiClient(
                        transport = HostUiTransport(context.host),
                        pluginId = context.metadata.id,
                    ),
                )
                val pong = routedProxy.ping()
                val routedState = routedProxy.state()
                Log.info("Host UI_CALL 自检：pong=$pong state=$routedState")
            }.onFailure { error ->
                Log.error("UI RPC 自检失败：${error.message}", tag = "TemplateUI")
            }
        }
    }

    override fun onDisable() {
        context.ui.unprovide("template")
        context.ui.unregister(PAGE.id)
        router.apiIds().forEach(router::unregister)
        Log.info("Template UI 已停止")
    }

    companion object {
        /** 页面元信息；后续接入 Host UI 注册表后改为 `ctx.ui.register(PAGE)`。 */
        val PAGE = UiPage(
            id = "main",
            title = "Template UI",
            icon = "template.svg",
            order = 10,
            entry = "index.html",
        )
    }
}
