package moe.lolosia.keel.api.di

/**
 * 插件运行时的单例注册表，供 `@Inject` 在同一插件内按契约类型解析实例。
 *
 * 由 KSP 生成的 `KeelPluginPublicApi.setup` 在登记 `@PublicApi` 单例时同步写入，
 * `KeelPluginInjector.reset` 在每次进入运行时前清空；跨插件契约仍走 `PluginContext`
 * 的访问器（它经 Host 查当前提供者）。
 */
object InjectionRegistry {

    private val instances = mutableMapOf<String, Any>()

    /** [typeId] 用契约的全限定名；一个类型只保留一个实例。 */
    fun register(typeId: String, instance: Any) {
        instances[typeId] = instance
    }

    /** 必须存在的单例；缺失时抛异常，交给插件启动失败路径处理。 */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> require(typeId: String): T =
        instances[typeId] as? T ?: error("没有可注入的单例：$typeId")

    /** 可缺省的单例；用于 `@Inject` 的可空属性。 */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(typeId: String): T? = instances[typeId] as? T

    fun clear() {
        instances.clear()
    }
}
