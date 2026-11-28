package moe.lolosia.keel.plugins.ai

import kotlinx.serialization.Serializable
import moe.lolosia.keel.plugins.ai.llm.LlmSettings

/**
 * `ai` 插件的私有配置（`config/plugins/ai.yaml`）。
 *
 * 凭据不入库：`llm.apiKey` 留空时由 [LlmSettings.apiKeyEnv] 指定的环境变量提供。
 */
@Serializable
data class AiConfig(
    val llm: LlmSettings = LlmSettings(),
)
