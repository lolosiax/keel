// 由 keel-plugin-ksp 生成，不要手改。
package moe.lolosia.keel.plugins.ai.api.dto

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.annotation.PublicApi

/** 一次对话请求。 */
@PublicApi
@Serializable
data class AiChatRequest(
    val messages: List<AiMessage> = emptyList(),
    /** 追加的系统提示词，排在最前面。 */
    val system: String? = null,
    /** 覆盖配置里的模型名。 */
    val model: String? = null,
    /** 覆盖配置里的采样温度。 */
    val temperature: Double? = null,
)
