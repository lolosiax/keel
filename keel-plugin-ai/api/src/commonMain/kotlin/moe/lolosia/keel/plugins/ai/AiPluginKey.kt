// 由 keel-plugin-ksp 生成，不要手改。
package moe.lolosia.keel.plugins.ai

import moe.lolosia.keel.api.share.PublicApiKey

/** `moe.lolosia.keel.plugins.ai.AiPlugin` 的跨插件类型 id；声明方与消费方必须一致。 */
const val AI_PLUGIN_TYPE_ID: String = "moe.lolosia.keel.plugins.ai.AiPlugin"

/** `moe.lolosia.keel.plugins.ai.AiPlugin` 的查找键。 */
val AiPluginKey = PublicApiKey<AiPlugin>(AI_PLUGIN_TYPE_ID)
