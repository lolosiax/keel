// 由 keel-plugin-ksp 生成，不要手改。
package moe.lolosia.keel.plugins.ai.api.service

import kotlinx.serialization.serializer
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.PublicApiBridge

/** `moe.lolosia.keel.plugins.ai.api.service.AiChat` 在消费方运行时里的代理。 */
class AiChatProxy(
    private val proxyHandle: Long,
) : moe.lolosia.keel.plugins.ai.api.service.AiChat {

    override suspend fun chat(req: moe.lolosia.keel.plugins.ai.api.dto.AiChatRequest): moe.lolosia.keel.plugins.ai.api.dto.AiChatReply {
        return ServiceWire.decode(serializer<moe.lolosia.keel.plugins.ai.api.dto.AiChatReply>(), PublicApiBridge.call(proxyHandle, "moe.lolosia.keel.plugins.ai.api.service.AiChat", "chat", ServiceWire.encode(serializer<moe.lolosia.keel.plugins.ai.api.dto.AiChatRequest>(), req)))
    }
}
