package moe.lolosia.keel.ui

import kotlinx.serialization.Serializable

/**
 * 一个可以由通用 WebView 壳展示的页面描述。
 *
 * 插件在注册 UI 页面时提供它；壳根据 [entry] 在页面区域加载对应插件自己的 wasm 页面。
 *
 * @property id 插件内唯一页面 id，例如 `live` / `mirror`
 * @property title 侧边栏显示标题
 * @property icon 图标资源路径（相对插件 `ui/`）或内置图标名
 * @property order 侧边栏排序，越小越靠前
 * @property group 侧边栏分组名；为空时归入默认分组
 * @property entry 页面入口文件（相对插件 UI 资源根）
 * @property badge 可选角标文本
 */
@Serializable
data class UiPage(
    val id: String,
    val title: String,
    val icon: String? = null,
    val order: Int = 100,
    val group: String? = null,
    val entry: String = "index.html",
    val badge: String? = null,
)

/** 宿主聚合后的页面条目：插件 id + 页面描述。 */
@Serializable
data class UiPageEntry(
    val pluginId: String,
    val page: UiPage,
)
