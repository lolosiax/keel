package moe.lolosia.keel.plugins.ai

import moe.lolosia.keel.api.web.ApiException
import moe.lolosia.keel.plugins.ai.llm.ChatTool

/**
 * 插件内的工具表。
 *
 * `@Tool` 方法由 `keel-ai-ksp` 生成到 [generatedTools]，`onLoad` 时一次性登记；
 * 之后只读，因此不需要额外的同步。
 */
internal object AiTools {

    private val tools = mutableMapOf<String, ChatTool>()

    /** 登记一批工具；同名后写覆盖先写。 */
    fun registerAll(list: List<ChatTool>) {
        list.forEach { tools[it.name] = it }
    }

    /** 当前全部工具。 */
    fun all(): List<ChatTool> = tools.values.toList()

    /** 按名字选取工具；未知名字按 400 处理。 */
    fun select(names: List<String>): List<ChatTool> {
        return names.distinct().map { name ->
            tools[name] ?: throw ApiException(400, "未知工具：$name")
        }
    }
}
