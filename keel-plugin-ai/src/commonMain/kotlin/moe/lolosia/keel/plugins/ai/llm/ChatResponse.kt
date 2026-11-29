package moe.lolosia.keel.plugins.ai.llm

/**
 * 一次完整对话的最终结果（对标 Spring AI 的 `ChatResponse`）。
 *
 * 工具轮次结束后返回最后一轮的助手消息；[toolCalls] 非空表示轮次上限耗尽的残留请求。
 *
 * @property content 最终文本
 * @property toolCalls 最后一轮模型请求的工具调用
 * @property finishReason 上游结束原因（`stop` / `length` / `tool_calls` 等）
 * @property usage 最后一轮的 token 用量
 */
data class ChatResponse(
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val finishReason: String? = null,
    val usage: ChatUsage? = null,
)
