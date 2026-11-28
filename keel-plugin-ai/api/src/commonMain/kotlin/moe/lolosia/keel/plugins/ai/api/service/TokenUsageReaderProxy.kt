// 由 keel-plugin-ksp 生成，不要手改。
package moe.lolosia.keel.plugins.ai.api.service

import kotlinx.serialization.serializer
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.PublicApiBridge

/** `moe.lolosia.keel.plugins.ai.api.service.TokenUsageReader` 在消费方运行时里的代理。 */
class TokenUsageReaderProxy(
    private val proxyHandle: Long,
) : moe.lolosia.keel.plugins.ai.api.service.TokenUsageReader {

    override suspend fun today(): moe.lolosia.keel.plugins.ai.api.dto.TokenUsageSnapshot {
        return ServiceWire.decode(serializer<moe.lolosia.keel.plugins.ai.api.dto.TokenUsageSnapshot>(), PublicApiBridge.call(proxyHandle, "moe.lolosia.keel.plugins.ai.api.service.TokenUsageReader", "today", ByteArray(0)))
    }

    override suspend fun recent(limit: Int): kotlin.collections.List<moe.lolosia.keel.plugins.ai.api.dto.TokenUsageBucket> {
        return ServiceWire.decode(serializer<kotlin.collections.List<moe.lolosia.keel.plugins.ai.api.dto.TokenUsageBucket>>(), PublicApiBridge.call(proxyHandle, "moe.lolosia.keel.plugins.ai.api.service.TokenUsageReader", "recent", ServiceWire.encode(serializer<Int>(), limit)))
    }
}
