package moe.lolosia.keel.plugins.ai.llm

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 用户消息里的一段内容，对应 OpenAI content 数组的元素。 */
@Serializable
sealed interface ContentPart {

    /** 纯文本。 */
    @Serializable
    @SerialName("text")
    data class Text(val text: String) : ContentPart

    /** 图片；[url] 为 http(s) 链接或 `data:<mime>;base64,…`，[detail] 为 `low` / `original` 等。 */
    @Serializable
    @SerialName("image_url")
    data class Image(val url: String, val detail: String? = null) : ContentPart
}

/** 模型请求的一次工具调用；[arguments] 是 JSON 字符串。 */
@Serializable
data class ToolCall(val id: String, val name: String, val arguments: String)

/**
 * 会话消息。系统提示词由每次请求现给，不落库。
 */
@Serializable
sealed interface ChatMessage {

    /** 角色名，与 OpenAI wire 一致。 */
    val role: String

    /** 系统提示词。 */
    @Serializable
    @SerialName("system")
    data class System(val text: String) : ChatMessage {
        override val role: String get() = "system"
    }

    /** 用户消息，内容为若干 [ContentPart]（图文混排）。 */
    @Serializable
    @SerialName("user")
    data class User(val parts: List<ContentPart>) : ChatMessage {
        override val role: String get() = "user"

        constructor(text: String) : this(listOf(ContentPart.Text(text)))
    }

    /** 助手消息：可能带文本、也可能带工具调用请求。 */
    @Serializable
    @SerialName("assistant")
    data class Assistant(
        val text: String? = null,
        val toolCalls: List<ToolCall> = emptyList(),
    ) : ChatMessage {
        override val role: String get() = "assistant"
    }

    /** 工具执行结果，[toolCallId] 对应 [Assistant.toolCalls] 里的 id。 */
    @Serializable
    @SerialName("tool")
    data class ToolResult(
        val toolCallId: String,
        val name: String,
        val content: String,
    ) : ChatMessage {
        override val role: String get() = "tool"
    }
}
