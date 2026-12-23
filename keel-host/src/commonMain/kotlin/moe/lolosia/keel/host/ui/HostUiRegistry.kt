package moe.lolosia.keel.host.ui

import moe.lolosia.keel.ui.UiPage
import moe.lolosia.keel.ui.UiPageEntry

/**
 * Host 侧聚合的 UI 页面注册表。
 *
 * 插件通过 `ctx.ui.register(UiPage)` 上报页面元信息，Host 按 manifest id 归属；
 * 页面按分组、顺序、插件 id、页面 id 排序，供通用 WebView 壳渲染侧边栏。
 */
internal object HostUiRegistry {

    private val pages = LinkedHashMap<String, LinkedHashMap<String, UiPage>>()

    fun register(pluginId: String, page: UiPage) {
        if (pluginId.isBlank() || page.id.isBlank()) return
        pages.getOrPut(pluginId) { LinkedHashMap() }[page.id] = page
    }

    /** 注销单个页面；[pageId] 为空时清空该插件全部页面。 */
    fun unregister(pluginId: String, pageId: String?) {
        if (pageId.isNullOrBlank()) {
            pages.remove(pluginId)
        } else {
            pages[pluginId]?.remove(pageId)
            if (pages[pluginId]?.isEmpty() == true) pages.remove(pluginId)
        }
    }

    fun clearPlugin(pluginId: String) {
        pages.remove(pluginId)
    }

    fun snapshot(): List<UiPageEntry> =
        pages.entries.flatMap { (pluginId, map) ->
            map.values.map { UiPageEntry(pluginId = pluginId, page = it) }
        }.sortedWith(
            compareBy<UiPageEntry>(
                { it.page.group ?: "" },
                { it.page.order },
                { it.pluginId },
                { it.page.id },
            ),
        )
}
