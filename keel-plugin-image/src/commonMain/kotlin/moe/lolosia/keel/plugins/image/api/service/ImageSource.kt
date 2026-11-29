package moe.lolosia.keel.plugins.image.api.service

import kotlinx.coroutines.flow.Flow
import moe.lolosia.keel.api.annotation.PublicApi
import moe.lolosia.keel.plugins.image.api.dto.ImageReadRequest

/**
 * 分块输入源。
 *
 * 由调用方或图片服务持有；[open] 返回的 `Flow<ByteArray>` 走共享流会话，
 * 每次拉取一块，形成背压，不把每个块都塞成事件泵上的独立消息。
 */
@PublicApi
interface ImageSource {

    /** 编码字节总数。 */
    suspend fun size(): Long

    /** 按区间分块读取；越界由实现拒绝。 */
    suspend fun open(request: ImageReadRequest): Flow<ByteArray>
}
