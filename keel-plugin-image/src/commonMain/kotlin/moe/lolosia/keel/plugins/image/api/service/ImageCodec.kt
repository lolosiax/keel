package moe.lolosia.keel.plugins.image.api.service

import kotlinx.coroutines.flow.Flow
import moe.lolosia.keel.api.annotation.PublicApi
import moe.lolosia.keel.plugins.image.api.dto.ImageCodecInfo
import moe.lolosia.keel.plugins.image.api.dto.ImageMeta

/**
 * 第三方格式的解析器。
 *
 * 插件实现本接口后调用 `ImageService.registerCodec` 注册；图片服务按 MIME 分派。
 * 输入用 [ImageSource]，输出用 `Flow<ByteArray>`，大图不会整块过线。
 *
 * v1 只要求解析（probe / decode）；远程编码暂未接入，`info.canEncode` 先保留语义。
 */
@PublicApi
interface ImageCodec {

    /** 注册信息，也是服务端的 id / 格式来源。 */
    suspend fun info(): ImageCodecInfo

    /** 只读头部；不是本 codec 的格式返回 `null`。 */
    suspend fun probe(source: ImageSource): ImageMeta?

    /** 解码为 RGBA8 原始字节流（行优先，无填充）；尺寸由 `probe` 给出。 */
    suspend fun decode(source: ImageSource): Flow<ByteArray>
}
