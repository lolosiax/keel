package moe.lolosia.keel.ui

/**
 * 标记一个可以被 WebView 页面调用的 UI API 接口。
 *
 * 接口里的 `suspend` 方法由 `keel-ui-ksp` 生成两侧代码：
 * - 页面侧（wasmJs）：`<Type>UiProxy`，把 suspend 调用变成带 callId 的 RPC；
 * - 插件侧（Native）：`<Type>UiDispatcher`，把 RPC 分发回实现类的 suspend 方法。
 *
 * 当前生成器支持 0 或 1 个参数、参数与返回值是 `Unit` / 基础类型 / `@Serializable` 类。
 *
 * @property id 稳定 API 标识；留空时取接口简单名的小写形式
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class UiApi(val id: String = "")
