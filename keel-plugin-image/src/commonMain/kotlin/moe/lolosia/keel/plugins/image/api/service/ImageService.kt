package moe.lolosia.keel.plugins.image.api.service

import kotlinx.coroutines.flow.Flow
import moe.lolosia.keel.api.annotation.PublicApi
import moe.lolosia.keel.plugins.image.api.dto.ImageCacheStats
import moe.lolosia.keel.plugins.image.api.dto.ImageCodecInfo
import moe.lolosia.keel.plugins.image.api.dto.ImageEncodeRequest
import moe.lolosia.keel.plugins.image.api.dto.ImageId
import moe.lolosia.keel.plugins.image.api.dto.ImageMeta
import moe.lolosia.keel.plugins.image.api.dto.ImagePixelReadRequest
import moe.lolosia.keel.plugins.image.api.dto.ImageThumbnailRequest

/**
 * 图片服务的唯一入口。
 *
 * 内置 PNG / JPEG / WebP / GIF 在服务进程内用 `keel-image` 解码；
 * 其他 MIME 通过 [registerCodec] 注册的插件 codec 处理。
 * 所有方法都是 `suspend`，重活由服务放到自己的 dispatcher 上，不阻塞 Worker。
 */
@PublicApi
interface ImageService {

    /** 存入原图并返回内容地址；同字节重复写入直接命中。 */
    suspend fun ingest(bytes: ByteArray): ImageId

    /** 分块读取并存入原图；用于 HTTP 上传等流式来源。 */
    suspend fun ingestFrom(source: ImageSource): ImageId

    /** 读取元信息；不存在返回 `null`。 */
    suspend fun meta(id: ImageId): ImageMeta?

    suspend fun has(id: ImageId): Boolean

    /** 删除原图、缩略图与内存解码结果。 */
    suspend fun evict(id: ImageId)

    suspend fun stats(): ImageCacheStats

    /** 把已存图片编码成 [ImageEncodeRequest.format]。 */
    suspend fun encode(request: ImageEncodeRequest): ByteArray

    /** 解码时按 [ImageThumbnailRequest.maxEdge] 缩放，再编码成目标格式。 */
    suspend fun thumbnail(request: ImageThumbnailRequest): ByteArray

    /** 原始编码字节，按块流出（HTTP 下载 / 转存用）。 */
    suspend fun openOriginal(id: ImageId): Flow<ByteArray>

    /** 原始 RGBA8 像素，按块流出。 */
    suspend fun openPixels(id: ImageId): Flow<ByteArray>

    /** 原始像素总字节数 = `width * height * 4`。 */
    suspend fun pixelBytes(id: ImageId): Long

    /** 原始像素的区间读取。 */
    suspend fun readPixels(request: ImagePixelReadRequest): Flow<ByteArray>

    /** 当前可用的 codec（内置在前，第三方按注册顺序）。 */
    suspend fun codecs(): List<ImageCodecInfo>

    /** 注册第三方 codec；id 或格式与已有 codec 冲突时返回 `false`。 */
    suspend fun registerCodec(codec: ImageCodec): Boolean

    /** 按 id 注销第三方 codec；内置 codec 不可注销。 */
    suspend fun unregisterCodec(id: String): Boolean
}
