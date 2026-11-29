package moe.lolosia.keel.api.annotation

/**
 * 声明一个需要由单例容器注入的属性。
 *
 * - 标在 `var` 属性上；`val`、`private`、`protected` 会在编译期报错；
 * - 类型必须是有单例提供者的 `@PublicApi` 契约（接口或插件本体）；
 * - 注入发生在 `onLoad` 之后、`onEnable` 之前；插件每次重新启用都会重新注入；
 * - 可空类型用 `ctx.xxxOrNull` 语义：提供者未启用时注入 `null`，非空类型会抛异常。
 *
 * 自动注入的目标目前是插件本体和 `@Singleton` 提供者实例；其它类可以在拿到实例后
 * 调用生成的 `KeelPluginInjector.inject(instance, ctx)` 手动注入。
 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.FIELD)
@Retention(AnnotationRetention.BINARY)
annotation class Inject
