package moe.lolosia.keel.api.scripts

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** 脚本运行时；P2 只有 Lua，JS 预留给 P3。 */
@Serializable
enum class ScriptRuntime {
    LUA,
    JS,
}

/**
 * 脚本的稳定标识。
 *
 * 对插件是不透明值；owner 由 Host 绑定，插件不能操作别的插件的脚本。
 * 同一名称重新装载会得到新 handle，旧 handle 只对在途调用有效。
 */
@Serializable
data class ScriptHandle(val value: Long)

/** 装载选项。 */
@Serializable
data class ScriptOptions(
    /** 是否由 Host 在插件 `onEnable` 之前自动装载。 */
    val autoLoad: Boolean = false,
)

/**
 * 脚本中间件声明。
 *
 * @property phase `ingress` / `preRoute` / `egress` / `outbound`（出站请求发出前）
 * @property scope `owner`（只拦自己的路由 / 自己发起的出站）/ `prefix` / `global`
 * @property order 同一阶段内的执行顺序，小的先执行
 * @property onError `reject` / `continue`；缺省时 ingress 拒绝、egress 放过
 */
@Serializable
data class ScriptMiddlewareSpec(
    val phase: String = "preRoute",
    val scope: String = "owner",
    val order: Int = 500,
    val onError: String? = null,
    val prefix: String? = null,
)

/** 脚本元信息；[Scripts.list] 的返回值。 */
@Serializable
data class ScriptInfo(
    val handle: ScriptHandle,
    val name: String,
    val runtime: ScriptRuntime = ScriptRuntime.LUA,
    val generation: Long = 0,
    val sizeBytes: Int = 0,
    val loadedAtMs: Long = 0,
    val autoLoad: Boolean = false,
    val middleware: List<ScriptMiddlewareSpec> = emptyList(),
)

/**
 * 插件内嵌脚本的入口。
 *
 * 脚本属于插件：资源放在包内 `lua/` 目录，由插件在运行时装载 / 卸载；
 * `plugin.json.scripts.defaults` 可以由 Host 在 `onEnable` 之前自动装载。
 *
 * 生命周期类操作（load / list / unload / registerMiddleware）走 Host 请求，
 * [invoke] 直接调用共享的 C 引擎，[post] 只写 outbox。
 */
interface Scripts {

    /** 装载一段源码；同名脚本视为新 generation。 */
    suspend fun load(
        name: String,
        source: String,
        runtime: ScriptRuntime = ScriptRuntime.LUA,
        options: ScriptOptions = ScriptOptions(),
    ): ScriptHandle

    /** 从本插件包内读取 `path`（如 `lua/audit.lua`）并装载。 */
    suspend fun loadResource(
        name: String,
        path: String,
        runtime: ScriptRuntime = ScriptRuntime.LUA,
        options: ScriptOptions = ScriptOptions(),
    ): ScriptHandle

    /** 登记一个可被脚本 `require(name)` 加载的模块；同名覆盖。 */
    suspend fun loadModule(name: String, source: String)

    /** 当前 owner 的脚本。 */
    suspend fun list(): List<ScriptInfo>

    /** 卸载脚本；对应中间件立即失效，在途调用用旧 generation 完成。 */
    suspend fun unload(handle: ScriptHandle)

    /** 调用脚本函数；[args] 为 null 表示无参数，脚本返回 nil 时结果为 null。 */
    suspend fun invoke(
        handle: ScriptHandle,
        function: String = "handle",
        args: JsonElement? = null,
    ): JsonElement?

    /** 把脚本注册成中间件；同一 handle 重复注册会覆盖同阶段声明。 */
    suspend fun registerMiddleware(handle: ScriptHandle, spec: ScriptMiddlewareSpec)

    /** 移除该脚本的全部中间件声明。 */
    suspend fun unregisterMiddleware(handle: ScriptHandle)

    /**
     * 脚本 → 插件 / 其他插件；只写 outbox，由 Host 定时转发。
     *
     * `target = "owner"` 发给本插件，`"<plugin-id>"` 发给其他插件；
     * 频道由收发双方约定，Host 会加上脚本名前缀。
     */
    fun post(handle: ScriptHandle, target: String, channel: String, payload: JsonElement? = null)
}
