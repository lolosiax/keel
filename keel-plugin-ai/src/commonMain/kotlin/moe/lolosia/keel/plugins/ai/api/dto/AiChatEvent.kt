package moe.lolosia.keel.plugins.ai.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/**
 * 流式对话事件。
 *
 * 跨插件 `Flow` 的元素必须是可序列化类型，这里用扁平的 [type] + 可选字段，
 * 不引入 sealed 层级。
 *
 * @property requestId 同一条流内的关联 id
 * @property type `delta` / `done` / `error`
 * @property delta [type] 为 `delta` 时的文本增量
 * @property content [type] 为 `done` 时的完整文本
 * @property usage [type] 为 `done` 时的累计 token 用量
 * @property message [type] 为 `error` 时的错误信息
 */
@PublicApi
@Serializable
data class AiChatEvent(
    val requestId: String,
    val type: String,
    val delta: String? = null,
    val content: String? = null,
    val usage: AiUsage? = null,
    val message: String? = null,
) {

    companion object {

        const val TYPE_DELTA: String = "delta"
        const val TYPE_DONE: String = "done"
        const val TYPE_ERROR: String = "error"

        /** 文本增量事件。 */
        fun delta(requestId: String, delta: String): AiChatEvent =
            AiChatEvent(requestId, TYPE_DELTA, delta = delta)

        /** 正常结束事件。 */
        fun done(requestId: String, content: String, usage: AiUsage? = null): AiChatEvent =
            AiChatEvent(requestId, TYPE_DONE, content = content, usage = usage)

        /** 错误事件。 */
        fun error(requestId: String, message: String): AiChatEvent =
            AiChatEvent(requestId, TYPE_ERROR, message = message)
    }
}
