package moe.lolosia.keel.plugins.ai

import moe.lolosia.keel.plugins.ai.llm.Tool
import moe.lolosia.keel.plugins.ai.llm.ToolParam

/**
 * 内置工具：时与回显，用于验证工具调用链路。
 *
 * `keel-ai-ksp` 把它们包装成 `ChatTool`，与业务 `@Tool` 一起登记到 [AiTools]。
 */
internal object AiBuiltinTools {

    /** 当前北京时间（东八区 `yyyy-MM-dd HH:mm:ss`）。 */
    @Tool(name = "current_time", description = "返回当前北京时间，格式 yyyy-MM-dd HH:mm:ss")
    fun currentTime(): String = nowText()

    /** 原样返回输入文本。 */
    @Tool(name = "echo", description = "原样返回输入文本")
    fun echo(@ToolParam("要返回的文本") text: String): String = text
}
