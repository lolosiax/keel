package moe.lolosia.keel.plugins.image

import moe.lolosia.keel.api.web.*
import moe.lolosia.keel.plugins.image.api.dto.ImageId
import moe.lolosia.keel.plugins.image.api.dto.ImageMeta

/**
 * 图片服务的 HTTP 入口。
 *
 * - `POST /api/image/ingest`：请求体是原始图片字节，返回 [ImageId]；
 * - `GET /api/image/{hash}/meta`：元信息；
 * - `GET /api/image/{hash}`：原始编码字节，流式输出。
 */
@Controller("/api/image")
object ImageController {

    private val service: ImageServiceImpl
        get() = ImageServiceImpl.instance()

    @POST("/ingest")
    suspend fun ingest(ctx: Context): ImageId =
        service.ingest(ctx.request().body)

    @GET("/{hash}/meta")
    suspend fun meta(ctx: Context, @Path("hash") hash: String): ImageMeta? =
        service.meta(ImageId(hash, ""))

    @GET("/{hash}")
    suspend fun original(ctx: Context, @Path("hash") hash: String): HttpResponse {
        val meta = service.meta(ImageId(hash, "")) ?: throw ApiException(404, "image not found")
        return HttpResponse(
            body = ResponseBody.Stream(
                flow = service.openOriginal(ImageId(hash, meta.format)),
                contentType = meta.format,
            ),
            envelope = false,
        )
    }
}
