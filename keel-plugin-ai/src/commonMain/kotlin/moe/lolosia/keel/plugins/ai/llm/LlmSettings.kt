package moe.lolosia.keel.plugins.ai.llm

import kotlinx.serialization.Serializable

/**
 * 大模型接入配置（OpenAI 兼容协议）。
 *
 * @property baseUrl 服务根地址（不含 `/chat/completions`）
 * @property apiKey 访问密钥；留空则从环境变量取
 * @property apiKeyEnv 提供密钥的环境变量名
 * @property model 模型名
 * @property temperature 采样温度；`null` 表示不发送该字段
 * @property maxToolRounds 单次对话允许的工具调用轮次上限
 * @property timeoutSeconds 单轮请求的整体超时（秒）
 */
@Serializable
data class LlmSettings(
    val baseUrl: String = "https://api.deepseek.com",
    val apiKey: String = "",
    val apiKeyEnv: String = "KEEL_AI_API_KEY",
    val model: String = "deepseek-flash",
    val temperature: Double? = null,
    val maxToolRounds: Int = 8,
    val timeoutSeconds: Int = 120,
)
