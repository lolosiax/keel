// 由 keel-plugin-ksp 生成，不要手改。
package moe.lolosia.keel.plugins.ai

import moe.lolosia.keel.api.PluginContext

/** 声明方插件 `moe.lolosia.keel.plugins.ai.AiPlugin` 的单例访问器；提供者未启用时抛异常。 */
val PluginContext.aiPlugin: AiPlugin
    get() {
        return publicApi.requireInstance(AiPluginKey) { AiPluginProxy(it) }
    }

/** 同 [aiPlugin]；提供者未启用时返回 null（可替换能力按缺席降级时用它）。 */
val PluginContext.aiPluginOrNull: AiPlugin?
    get() {
        return publicApi.getInstance(AiPluginKey) { AiPluginProxy(it) }
    }
