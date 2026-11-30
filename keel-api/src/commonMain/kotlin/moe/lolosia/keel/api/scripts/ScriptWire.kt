package moe.lolosia.keel.api.scripts

import kotlinx.serialization.Serializable

/** 请求：装载脚本。owner 由 Host 按事件来源绑定。 */
@Serializable
data class ScriptLoadRequest(
    val name: String,
    val source: String,
    val autoLoad: Boolean = false,
)

/** 应答：新 handle 与 generation。 */
@Serializable
data class ScriptLoadReply(
    val handle: Long,
    val generation: Long = 0,
)

/** 请求：登记 `require` 模块。 */
@Serializable
data class ScriptModuleRequest(
    val name: String,
    val source: String,
)

/** 应答：owner 的脚本列表。 */
@Serializable
data class ScriptListReply(
    val scripts: List<ScriptInfo> = emptyList(),
)

/** 请求：卸载脚本。 */
@Serializable
data class ScriptUnloadRequest(
    val handle: Long,
)

/** 请求：注册 / 注销脚本中间件。 */
@Serializable
data class ScriptMiddlewareRequest(
    val handle: Long,
    val spec: ScriptMiddlewareSpec? = null,
)
