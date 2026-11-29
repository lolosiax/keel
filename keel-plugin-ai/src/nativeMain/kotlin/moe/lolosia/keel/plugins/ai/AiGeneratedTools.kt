package moe.lolosia.keel.plugins.ai

import moe.lolosia.keel.plugins.ai.llm.ChatTool

/** 由 `keel-ai-ksp` 在各目标生成：全部 `@Tool` 方法的 `ChatTool` 包装。 */
internal expect fun generatedTools(): List<ChatTool>
