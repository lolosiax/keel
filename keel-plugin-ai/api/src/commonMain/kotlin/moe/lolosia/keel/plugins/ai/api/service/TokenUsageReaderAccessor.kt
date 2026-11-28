// 由 keel-plugin-ksp 生成，不要手改。
package moe.lolosia.keel.plugins.ai.api.service

import moe.lolosia.keel.api.PluginContext

/** 声明方插件 `moe.lolosia.keel.plugins.ai.api.service.TokenUsageReader` 的单例访问器；提供者未启用时抛异常。 */
val PluginContext.tokenUsageReader: TokenUsageReader
    get() {
        return publicApi.requireInstance(TokenUsageReaderKey) { TokenUsageReaderProxy(it) }
    }

/** 同 [tokenUsageReader]；提供者未启用时返回 null（可替换能力按缺席降级时用它）。 */
val PluginContext.tokenUsageReaderOrNull: TokenUsageReader?
    get() {
        return publicApi.getInstance(TokenUsageReaderKey) { TokenUsageReaderProxy(it) }
    }
