package moe.lolosia.keel.api.share

import moe.lolosia.keel.api.PluginContext

/**
 * 插件侧依赖注入入口，由 `keel-plugin-ksp` 生成固定名 `KeelPluginInjector`。
 *
 * Worker 在每次进入插件运行时（`onLoad` 之后、`onEnable` 之前）调用 [reset]，
 * 随后生成的 `KeelPluginPublicApi.setup` 对插件本体与单例提供者调用 [inject]。
 * Host 在任意插件启停后向其它插件投递刷新事件，Worker 调 [refresh] 重新注入，
 * 避免跨插件单例代理在提供者重载后变成旧句柄。
 */
interface GeneratedInjector {

    /** 清空上一轮的注入目标；与 [inject] 成对使用。 */
    fun reset()

    /** 注入一个实例，并登记为后续 [refresh] 的目标。 */
    fun inject(target: Any, context: PluginContext)

    /** 对所有已登记目标重新注入。 */
    fun refresh(context: PluginContext)

    /** 没有生成物时使用的空实现。 */
    object Empty : GeneratedInjector {
        override fun reset() {}
        override fun inject(target: Any, context: PluginContext) {}
        override fun refresh(context: PluginContext) {}
    }
}
