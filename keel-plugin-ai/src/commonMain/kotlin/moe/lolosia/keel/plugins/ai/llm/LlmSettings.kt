package moe.lolosia.keel.plugins.ai.llm

import kotlinx.serialization.Serializable

/**
 * 大模型接入配置（OpenAI 兼容协议）。
 *
 * @property baseUrl 服务根地址（不含 completions 路径）
 * @property completionsPath 对话补全路径，默认 `/chat/completions`
 * @property apiKey 访问密钥；留空则从环境变量取
 * @property apiKeyEnv 提供密钥的环境变量名
 * @property model 模型名
 * @property temperature 采样温度；`null` 表示不发送该字段
 * @property maxTokens 生成上限；`null` 表示不发送
 * @property topP 核采样；`null` 表示不发送
 * @property stop 停止词
 * @property presencePenalty 存在惩罚
 * @property frequencyPenalty 频率惩罚
 * @property seed 随机种子
 * @property responseFormat OpenAI `response_format.type`：`text` / `json_object`
 * @property maxToolRounds 单次对话允许的工具调用轮次上限
 * @property timeoutSeconds 单轮请求的整体超时（秒）
 */
@Serializable
data class LlmSettings(
    val baseUrl: String = "https://api.deepseek.com",
    val completionsPath: String = "/chat/completions",
    val apiKey: String = "",
    val apiKeyEnv: String = "KEEL_AI_API_KEY",
    val model: String = "deepseek-flash",
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val topP: Double? = null,
    val stop: List<String> = emptyList(),
    val presencePenalty: Double? = null,
    val frequencyPenalty: Double? = null,
    val seed: Long? = null,
    val responseFormat: String? = null,
    val maxToolRounds: Int = 8,
    val timeoutSeconds: Int = 120,
) {

    /** 把配置折算成默认请求选项。 */
    fun toOptions(): ChatOptions = ChatOptions(
        model = model,
        temperature = temperature,
        maxTokens = maxTokens,
        topP = topP,
        stop = stop,
        presencePenalty = presencePenalty,
        frequencyPenalty = frequencyPenalty,
        seed = seed,
        responseFormat = responseFormat,
    )
}
