package moe.lolosia.keel.plugins.image

import kotlinx.coroutines.flow.flowOf
import moe.lolosia.keel.api.web.*
import moe.lolosia.keel.plugins.image.api.dto.ImageCrop
import moe.lolosia.keel.plugins.image.api.dto.ImageId
import moe.lolosia.keel.plugins.image.api.dto.ImageMeta
import moe.lolosia.keel.plugins.image.api.dto.ImageThumbnailRequest

/**
 * 图片服务的 HTTP 入口。
 *
 * - `POST /api/image/ingest`：请求体是原始图片字节，返回 [ImageId]；
 * - `GET /api/image/{hash}/meta`：元信息；
 * - `GET /api/image/{hash}/thumb`：按需缩略图；
 * - `GET /api/image/{hash}`：原始编码字节，支持 ETag / 单段 Range。
 *
 * 自定义路由不走 Host 的 `/res/` 条件请求，所以缓存与 Range 在这里自己处理。
 */
@Controller("/api/image")
object ImageController {

    private val service: ImageServiceImpl
        get() = ImageServiceImpl.instance()

    @POST("/ingest")
    suspend fun ingest(ctx: Context): ImageId =
        service.ingest(ctx.bodyBytes(service.maxInputBytes()))

    @GET("/{hash}/meta")
    suspend fun meta(ctx: Context, @Path("hash") hash: String): ImageMeta? =
        service.meta(ImageId(hash, ""))

    @GET("/{hash}/thumb")
    suspend fun thumbnail(ctx: Context, @Path("hash") hash: String): HttpResponse {
        val meta = service.meta(ImageId(hash, "")) ?: throw ApiException(404, "image not found")
        val edge = ctx.query("edge")?.toIntOrNull() ?: DEFAULT_THUMB_EDGE
        if (edge !in 1..service.maxThumbEdge()) {
            throw ApiException(400, "edge must be in 1..${service.maxThumbEdge()}")
        }
        val format = ctx.query("format") ?: DEFAULT_THUMB_FORMAT
        if (!service.supportsEncode(format)) {
            throw ApiException(400, "unsupported thumbnail format: $format")
        }
        val quality = (ctx.query("quality")?.toIntOrNull() ?: DEFAULT_QUALITY).coerceIn(1, 100)
        val fit = ctx.query("fit") ?: "contain"
        if (fit != "contain" && fit != "cover") {
            throw ApiException(400, "fit must be contain or cover: $fit")
        }
        val crop = parseCrop(ctx.query("crop"))
        val etag = "W/\"$hash-$edge-$quality-${format.replace('/', '-')}-$fit-" +
            "${crop?.let { "${it.x},${it.y},${it.width},${it.height}" } ?: "full"}\""
        val headers = mapOf(
            "ETag" to etag,
            "Cache-Control" to IMMUTABLE_CACHE,
        )
        if (etagMatches(ctx.header("If-None-Match"), etag)) {
            return HttpResponse(status = 304, headers = headers, body = ResponseBody.Empty, envelope = false)
        }
        val bytes = service.thumbnail(
            ImageThumbnailRequest(
                id = ImageId(hash, meta.format),
                maxEdge = edge,
                format = format,
                quality = quality,
                crop = crop,
                fit = fit,
            )
        )
        return HttpResponse(
            status = 200,
            headers = headers,
            body = ResponseBody.Bytes(bytes, format),
            envelope = false,
        )
    }

    @GET("/{hash}")
    suspend fun original(ctx: Context, @Path("hash") hash: String): HttpResponse {
        val meta = service.meta(ImageId(hash, "")) ?: throw ApiException(404, "image not found")
        val id = ImageId(hash, meta.format)
        val etag = "\"$hash\""
        val headers = mapOf(
            "ETag" to etag,
            "Cache-Control" to IMMUTABLE_CACHE,
            "Accept-Ranges" to "bytes",
        )
        if (etagMatches(ctx.header("If-None-Match"), etag)) {
            return HttpResponse(status = 304, headers = headers, body = ResponseBody.Empty, envelope = false)
        }
        val size = service.originalSize(id) ?: throw ApiException(404, "image not found")
        return when (val range = parseRange(ctx.header("Range"), size)) {
            is RangeResult.Ok -> {
                val length = range.end - range.start + 1
                val bytes = service.readOriginalRange(id, range.start, length)
                    ?: throw ApiException(404, "image not found")
                HttpResponse(
                    status = 206,
                    headers = headers + mapOf(
                        "Content-Range" to "bytes ${range.start}-${range.end}/$size",
                    ),
                    body = ResponseBody.Stream(flowOf(bytes), meta.format),
                    envelope = false,
                )
            }

            RangeResult.Unsatisfiable -> HttpResponse(
                status = 416,
                headers = headers + mapOf("Content-Range" to "bytes */$size"),
                body = ResponseBody.Empty,
                envelope = false,
            )

            RangeResult.None -> HttpResponse(
                status = 200,
                headers = headers,
                body = ResponseBody.Stream(service.openOriginal(id), meta.format),
                envelope = false,
            )
        }
    }

    private const val DEFAULT_THUMB_EDGE = 256
    private const val DEFAULT_THUMB_FORMAT = "image/webp"
    private const val DEFAULT_QUALITY = 90
    private const val IMMUTABLE_CACHE = "public, max-age=31536000, immutable"

    private sealed interface RangeResult {
        data object None : RangeResult
        data object Unsatisfiable : RangeResult
        data class Ok(val start: Long, val end: Long) : RangeResult
    }

    /** 单段 Range；多段或语法不认识的请求按整包处理。 */
    private fun parseRange(value: String?, size: Long): RangeResult {
        if (value.isNullOrBlank() || size <= 0L) return RangeResult.None
        if (!value.startsWith("bytes=")) return RangeResult.None
        val spec = value.removePrefix("bytes=").trim()
        if (spec.isEmpty() || spec.contains(',')) return RangeResult.None
        val dash = spec.indexOf('-')
        if (dash < 0) return RangeResult.None
        val startText = spec.substring(0, dash).trim()
        val endText = spec.substring(dash + 1).trim()

        if (startText.isEmpty()) {
            val suffix = endText.toLongOrNull() ?: return RangeResult.None
            if (suffix <= 0L) return RangeResult.Unsatisfiable
            return RangeResult.Ok(maxOf(0L, size - suffix), size - 1)
        }

        val start = startText.toLongOrNull() ?: return RangeResult.None
        if (start < 0L || start >= size) return RangeResult.Unsatisfiable
        val end = if (endText.isEmpty()) size - 1 else (endText.toLongOrNull() ?: return RangeResult.None)
        if (end < start) return RangeResult.None
        return RangeResult.Ok(start, minOf(end, size - 1))
    }

    /** `crop=x,y,w,h`，归一化 0..1；格式不对返回 400。 */
    private fun parseCrop(value: String?): ImageCrop? {
        if (value.isNullOrBlank()) return null
        val parts = value.split(',').map { it.trim().toDoubleOrNull() }
        if (parts.size != 4 || parts.any { it == null }) {
            throw ApiException(400, "crop must be x,y,width,height")
        }
        return ImageCrop(parts[0]!!, parts[1]!!, parts[2]!!, parts[3]!!)
    }

    private fun etagMatches(header: String?, etag: String): Boolean =
        header?.split(',')?.any { it.trim().removePrefix("W/") == etag.removePrefix("W/") } == true
}
