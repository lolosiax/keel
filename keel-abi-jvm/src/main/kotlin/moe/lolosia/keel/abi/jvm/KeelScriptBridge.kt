package moe.lolosia.keel.abi.jvm

import kotlin.concurrent.Volatile

/**
 * Host 注册的内嵌脚本引擎。
 *
 * 与 [KeelDatabaseBridge] 一样，这个包在插件 ClassLoader 里是 parent-first：
 * Host 与插件看到的是同一个对象，所以脚本生命周期与调用不需要把 Lua 状态跨运行时搬运。
 *
 * 方法签名只出现 JDK 类型 / 基本类型 / `String`，JSON 一律以文本传递。
 * 调用方负责校验 owner；Host 侧实现按 owner 隔离脚本、模块与 outbox。
 */
object KeelScriptBridge {

    /** Host 启动时注入；没有脚本引擎时为 null。 */
    @Volatile
    var provider: KeelScriptProvider? = null
}

/** 脚本引擎契约；语义与 Native 的 `KeelScriptApi` 函数表一致。 */
interface KeelScriptProvider {

    /** 装载 / 替换脚本，返回新 handle；同名脚本视为新 generation。 */
    fun loadScript(owner: String, name: String, source: String): Long

    /** 登记一个可被 `require` 加载的模块；同名覆盖。 */
    fun loadModule(owner: String, name: String, source: String)

    /** 卸载脚本；在途调用继续用旧 generation 完成。 */
    fun unloadScript(owner: String, handle: Long)

    /** owner 的脚本列表，原始 JSON 数组。 */
    fun listScripts(owner: String): String?

    /** 调用脚本函数；返回值 JSON，脚本返回 nil 时为 null。 */
    fun invoke(owner: String, handle: Long, function: String?, argsJson: String?): String?

    /** 脚本 → 插件 / 其他插件；只写 outbox。 */
    fun post(owner: String, handle: Long, target: String, channel: String, payloadJson: String?)

    /** 取走全部待转发消息（JSON 数组）。 */
    fun pollOutbox(): String?

    /** 取走全部脚本日志（JSON 数组）。 */
    fun drainLogs(): String?

    /** owner（null 表示全部）的调用统计（JSON 对象）。 */
    fun stats(owner: String?): String?

    /** 插件停用 / 卸载：撤销 owner 的全部脚本、模块、outbox 与日志。 */
    fun unloadOwner(owner: String)
}
