package moe.lolosia.keel.api.ui

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.host.HostLink
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.ui.UiApiHandler
import moe.lolosia.keel.ui.UiPage
import moe.lolosia.keel.ui.UiPageEntry
import moe.lolosia.keel.ui.UiRpcRouter
import moe.lolosia.keel.ui.UiTransport

/** 注销页面请求；[pageId] 为空表示清空本插件已登记的全部页面。 */
@Serializable
data class UiPageUnregisterRequest(
    val pageId: String? = null,
)

/** Host 返回的页面列表。 */
@Serializable
data class UiPagesReply(
    val pages: List<UiPageEntry> = emptyList(),
)

/**
 * 插件的 UI 能力入口（`ctx.ui`）。
 *
 * - [register] / [unregister] 把页面元信息登记到 Host，供 WebView 壳插件渲染侧边栏；
 * - [provide] / [unprovide] 把生成的 `UiApiDispatcher` 挂到本插件的 UI RPC 路由表，
 *   Host 转发 `UI_CALL` 时由它分发回插件的 suspend 方法；
 * - [pages] 查询 Host 聚合后的页面列表（通常供壳插件或调试使用）。
 */
interface UiRegistry {

    fun register(page: UiPage)

    fun unregister(pageId: String)

    fun provide(handler: UiApiHandler)

    fun unprovide(apiId: String)

    /** 查询 Host 聚合后的页面列表；挂起等待，避免阻塞 Worker。 */
    suspend fun pages(): List<UiPageEntry>
}

/**
 * 插件侧的 Host 路由 UI 传输。
 *
 * 壳插件（或调试自检）把一次 UI 调用通过 `HostSubjects.UI_CALL` 发给 Host，
 * 由 Host 转发到目标插件的 Worker；返回的字节就是目标插件的 `UiCallReply`。
 */
class HostUiTransport(private val host: HostLink) : UiTransport {
    override suspend fun request(payload: ByteArray): ByteArray =
        host.requestAsync(HostSubjects.UI_CALL, payload)
}

/** 当前插件上下文的 UI 路由表；Worker 侧处理 `UI_CALL` 时读取。 */
internal object PluginUiRuntime {
    var router: UiRpcRouter? = null
}

internal class PluginUiRegistry(
    pluginId: String,
    private val host: HostLink,
) : UiRegistry {

    val router = UiRpcRouter(pluginId)

    override fun register(page: UiPage) {
        host.post(
            HostSubjects.UI_PAGE_REGISTER,
            ServiceWire.encode(UiPage.serializer(), page),
        )
    }

    override fun unregister(pageId: String) {
        host.post(
            HostSubjects.UI_PAGE_UNREGISTER,
            ServiceWire.encode(
                UiPageUnregisterRequest.serializer(),
                UiPageUnregisterRequest(pageId),
            ),
        )
    }

    override fun provide(handler: UiApiHandler) {
        router.register(handler)
    }

    override fun unprovide(apiId: String) {
        router.unregister(apiId)
    }

    override suspend fun pages(): List<UiPageEntry> =
        ServiceWire.decode(
            UiPagesReply.serializer(),
            host.requestAsync(HostSubjects.UI_PAGES_LIST, ByteArray(0)),
        ).pages
}
