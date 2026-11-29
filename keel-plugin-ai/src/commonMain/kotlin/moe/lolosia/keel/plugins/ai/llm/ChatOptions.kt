package moe.lolosia.keel.plugins.ai.llm

/**
 * 一次对话的请求选项（对标 Spring AI 的 `ChatOptions`）。
 *
 * 字段为 `null` 表示沿用下层配置，不发送该字段；[merge] 用非空字段覆盖。
 *
 * @property model 模型名
 * @property temperature 采样温度
 * @property maxTokens 生成上限
 * @property topP 核采样
 * @property stop 停止词
 * @property presencePenalty 存在惩罚
 * @property frequencyPenalty 频率惩罚
 * @property seed 随机种子
 * @property responseFormat OpenAI `response_format.type`：`text` / `json_object`
 */
data class ChatOptions(
    val model: String? = null,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val topP: Double? = null,
    val stop: List<String> = emptyList(),
    val presencePenalty: Double? = null,
    val frequencyPenalty: Double? = null,
    val seed: Long? = null,
    val responseFormat: String? = null,
) {

    /** 用 [overrides] 的非空字段覆盖当前选项；[stop] 为空时保留原值。 */
    fun merge(overrides: ChatOptions): ChatOptions = ChatOptions(
        model = overrides.model ?: model,
        temperature = overrides.temperature ?: temperature,
        maxTokens = overrides.maxTokens ?: maxTokens,
        topP = overrides.topP ?: topP,
        stop = overrides.stop.ifEmpty { stop },
        presencePenalty = overrides.presencePenalty ?: presencePenalty,
        frequencyPenalty = overrides.frequencyPenalty ?: frequencyPenalty,
        seed = overrides.seed ?: seed,
        responseFormat = overrides.responseFormat ?: responseFormat,
    )
}
