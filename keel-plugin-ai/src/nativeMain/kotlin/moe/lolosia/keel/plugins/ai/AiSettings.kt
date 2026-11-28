package moe.lolosia.keel.plugins.ai

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.config.read
import moe.lolosia.keel.plugins.ai.llm.LlmSettings
import platform.posix.getenv

/**
 * 插件配置读取 + 凭据解析。
 *
 * 配置文件缺失 / 字段不全时按 [AiConfig] 的默认值兜底，不让插件启动失败；
 * `llm.apiKey` 留空时读 [LlmSettings.apiKeyEnv] 指定的环境变量。
 */
internal class AiSettings(private val context: PluginContext) {

    fun load(): AiConfig = runCatching { context.config.read<AiConfig>() }
        .getOrDefault(AiConfig())

    /** 运行期配置：密钥已按「配置优先、环境变量兜底」解析。 */
    fun resolve(): LlmSettings {
        val llm = load().llm
        val key = llm.apiKey.takeIf { it.isNotBlank() } ?: envOf(llm.apiKeyEnv).orEmpty()
        return llm.copy(apiKey = key)
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun envOf(name: String): String? =
        name.takeIf { it.isNotBlank() }?.let { getenv(it)?.toKString() }
}
