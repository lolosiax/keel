package moe.lolosia.keel.plugins.image

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.annotation.Singleton
import moe.lolosia.keel.api.config.read
import moe.lolosia.keel.api.onWorker
import moe.lolosia.keel.image.DecodeLimits
import moe.lolosia.keel.image.ImageCodecs
import moe.lolosia.keel.image.ImageData
import moe.lolosia.keel.image.ImageException
import moe.lolosia.keel.image.ImageFormat
import moe.lolosia.keel.image.ImageInfo
import moe.lolosia.keel.image.ImageOps
import moe.lolosia.keel.image.ImageTooLargeException
import moe.lolosia.keel.plugins.image.api.dto.ImageCacheStats
import moe.lolosia.keel.plugins.image.api.dto.ImageCodecInfo
import moe.lolosia.keel.plugins.image.api.dto.ImageCrop
import moe.lolosia.keel.plugins.image.api.dto.ImageEncodeRequest
import moe.lolosia.keel.plugins.image.api.dto.ImageId
import moe.lolosia.keel.plugins.image.api.dto.ImageMeta
import moe.lolosia.keel.plugins.image.api.dto.ImagePixelReadRequest
import moe.lolosia.keel.plugins.image.api.dto.ImageReadRequest
import moe.lolosia.keel.plugins.image.api.dto.ImageThumbnailRequest
import moe.lolosia.keel.plugins.image.api.service.ImageCodec
import moe.lolosia.keel.plugins.image.api.service.ImageService
import moe.lolosia.keel.plugins.image.api.service.ImageSource
import moe.lolosia.keel.image.ImageCodec as KeelImageCodec

/**
 * 图片服务实现。
 *
 * - 内置格式在服务进程内用 `keel-image` 解码，不跨插件；
 * - 第三方格式按 MIME 分派到注册的 [ImageCodec] 代理；
 * - 原图按 SHA-256 内容寻址，元数据与缩略图落 `ctx.dataDir`；
 * - 全尺寸解码结果进内存 LRU，IO / 解码不阻塞 Worker。
 */
@OptIn(ExperimentalAtomicApi::class)
@Singleton
class ImageServiceImpl(private val context: PluginContext) : ImageService {

    private val config: ImageConfig = context.config.read<ImageConfig>()
    private val store = ImageStore(context.dataDir, config.thumbnailCacheBytes)
    private val limits = DecodeLimits(maxPixels = config.maxPixels, maxDimension = config.maxDimension)
    private val cache = DecodedCache(config.decodedCacheBytes)
    private val decodeSlots = Semaphore(config.decodeConcurrency.coerceAtLeast(1))
    private val registryMutex = Mutex()

    private val hits = AtomicLong(0)
    private val misses = AtomicLong(0)
    private val ingestSeq = AtomicLong(0)

    private val builtinFormats: Set<String> =
        ImageCodecs.providers().flatMap { provider -> provider.formats }.map { it.mime }.toSet()

    private val builtinInfos: List<ImageCodecInfo> = ImageCodecs.providers().map { provider ->
        ImageCodecInfo(
            id = provider.id,
            formats = provider.formats.map { it.mime },
            canEncode = provider.id != "gif",
        )
    }

    private val builtinIds: Set<String> = builtinInfos.map { it.id }.toSet()

    init {
        current = this
    }

    private class Remote(val codec: ImageCodec, val info: ImageCodecInfo)

    @Volatile
    private var remotes: Map<String, Remote> = emptyMap()

    // ---------------------------------------------------------------- 存取

    override suspend fun ingest(bytes: ByteArray): ImageId {
        require(bytes.isNotEmpty()) { "empty image data" }
        require(bytes.size <= config.maxInputBytes) {
            "image is ${bytes.size} bytes, maxInputBytes=${config.maxInputBytes}"
        }
        val hash = Sha256().apply { update(bytes) }.digestHex()
        return withContext(context.dispatchers.io) {
            if (!store.exists(hash)) store.writeOriginal(hash, bytes)
            val meta = store.readMeta(hash) ?: run {
                val info = KeelImageCodec.probe(bytes, config.defaultTimezoneOffsetMinutes)
                val meta = info.toMeta()
                store.writeMeta(hash, meta)
                meta
            }
            ImageId(hash = hash, format = meta.format)
        }
    }

    override suspend fun ingestFrom(source: ImageSource): ImageId {
        val size = source.size()
        require(size in 1..config.maxInputBytes) {
            "source is $size bytes, maxInputBytes=${config.maxInputBytes}"
        }
        val digest = Sha256()
        var total = 0L
        val temp = store.tempPath("ingest-${ingestSeq.addAndFetch(1)}-${size}")
        try {
            withContext(context.dispatchers.io) {
                ImageFs.delete(temp)
                source.open(ImageReadRequest(offset = 0, length = size)).collect { chunk ->
                    if (chunk.isEmpty()) return@collect
                    total += chunk.size
                    require(total <= config.maxInputBytes) {
                        "source returned more than ${config.maxInputBytes} bytes"
                    }
                    digest.update(chunk)
                    ImageFs.appendBytes(temp, chunk)
                }
            }
            require(total > 0) { "source is empty" }
            val hash = digest.digestHex()
            return withContext(context.dispatchers.io) {
                if (store.exists(hash)) {
                    ImageFs.delete(temp)
                } else {
                    store.commitTemp(hash, temp)
                }
                val meta = store.readMeta(hash) ?: run {
                    val bytes = store.readOriginal(hash)
                        ?: throw ImageException("image not found: $hash")
                    val info = KeelImageCodec.probe(bytes, config.defaultTimezoneOffsetMinutes)
                    val meta = info.toMeta()
                    store.writeMeta(hash, meta)
                    meta
                }
                ImageId(hash = hash, format = meta.format)
            }
        } catch (e: Throwable) {
            withContext(context.dispatchers.io) { ImageFs.delete(temp) }
            throw e
        }
    }

    override suspend fun meta(id: ImageId): ImageMeta? {
        if (!withContext(context.dispatchers.io) { store.exists(id.hash) }) return null
        return loadMeta(id.hash)
    }

    override suspend fun has(id: ImageId): Boolean = withContext(context.dispatchers.io) {
        store.exists(id.hash)
    }

    override suspend fun evict(id: ImageId) {
        withContext(context.dispatchers.io) { store.delete(id.hash) }
        cache.remove(id.hash)
    }

    override suspend fun stats(): ImageCacheStats {
        val (originals, originalBytes) = withContext(context.dispatchers.io) { store.originalStats() }
        val (thumbnails, thumbnailBytes) = withContext(context.dispatchers.io) { store.thumbnailStats() }
        val (decoded, decodedBytes) = cache.stats()
        return ImageCacheStats(
            originals = originals,
            originalBytes = originalBytes,
            decoded = decoded,
            decodedBytes = decodedBytes,
            thumbnails = thumbnails,
            thumbnailBytes = thumbnailBytes,
            hits = hits.load(),
            misses = misses.load(),
        )
    }

    // ---------------------------------------------------------------- 编码 / 缩略图

    override suspend fun encode(request: ImageEncodeRequest): ByteArray {
        val data = decodeFull(request.id)
        return encodeData(data, request.format, request.quality)
    }

    override suspend fun thumbnail(request: ImageThumbnailRequest): ByteArray {
        require(request.maxEdge > 0) { "maxEdge must be positive: ${request.maxEdge}" }
        require(request.fit == "contain" || request.fit == "cover") {
            "fit must be contain or cover: ${request.fit}"
        }
        val crop = normalizeCrop(request.crop)
        val quality = request.quality.coerceIn(1, 100)
        val pipeline = pipelineKey(crop, request.fit)
        val cached = withContext(context.dispatchers.io) {
            store.readThumbnail(request.id.hash, request.maxEdge, quality, request.format, pipeline)
        }
        if (cached != null) return cached

        val data = thumbnailData(request, crop)
        val bytes = encodeData(data, request.format, quality)
        withContext(context.dispatchers.io) {
            store.writeThumbnail(request.id.hash, request.maxEdge, quality, request.format, bytes, pipeline)
        }
        return bytes
    }

    private suspend fun thumbnailData(request: ImageThumbnailRequest, crop: ImageCrop?): ImageData {
        // 裁剪后只保留一小块，解码目标要按裁剪占比放大，否则缩略图会糊。
        val decodeEdge = if (crop == null) {
            request.maxEdge
        } else {
            val side = minOf(crop.width, crop.height).coerceAtLeast(0.01)
            (request.maxEdge / side).toInt().coerceIn(request.maxEdge, config.maxDimension)
        }
        val decoded = decodeScaled(request.id, decodeEdge)
        val cropped = if (crop == null) {
            decoded
        } else {
            val x = (crop.x * decoded.width).toInt().coerceIn(0, decoded.width - 1)
            val y = (crop.y * decoded.height).toInt().coerceIn(0, decoded.height - 1)
            val width = (crop.width * decoded.width).toInt().coerceIn(1, decoded.width - x)
            val height = (crop.height * decoded.height).toInt().coerceIn(1, decoded.height - y)
            ImageOps.crop(decoded, x, y, width, height)
        }
        return if (request.fit == "cover") coverSquare(cropped, request.maxEdge)
        else ImageOps.thumbnail(cropped, request.maxEdge)
    }

    /** 先等比放大到短边等于 [size]，再中心裁成正方形。 */
    private fun coverSquare(image: ImageData, size: Int): ImageData {
        val shortEdge = minOf(image.width, image.height)
        if (shortEdge <= 0) return image
        val scale = size.toDouble() / shortEdge
        val width = maxOf(size, (image.width * scale).toInt())
        val height = maxOf(size, (image.height * scale).toInt())
        val scaled = if (width == image.width && height == image.height) image
        else ImageOps.resize(image, width, height)
        val x = (scaled.width - size) / 2
        val y = (scaled.height - size) / 2
        return ImageOps.crop(scaled, x, y, size, size)
    }

    private fun normalizeCrop(crop: ImageCrop?): ImageCrop? {
        if (crop == null) return null
        require(crop.x >= 0.0 && crop.y >= 0.0) { "crop origin must be non-negative" }
        require(crop.width > 0.0 && crop.height > 0.0) { "crop size must be positive" }
        require(crop.x + crop.width <= 1.0001 && crop.y + crop.height <= 1.0001) {
            "crop rect exceeds image: $crop"
        }
        return crop
    }

    private fun pipelineKey(crop: ImageCrop?, fit: String): String {
        if (crop == null && fit == "contain") return ""
        val text = "${crop?.x},${crop?.y},${crop?.width},${crop?.height}|$fit"
        return Sha256().apply { update(text.encodeToByteArray()) }.digestHex().take(16)
    }

    override suspend fun pixelBytes(id: ImageId): Long {
        val meta = requireMeta(id)
        return meta.width.toLong() * meta.height * 4
    }

    override suspend fun openOriginal(id: ImageId): Flow<ByteArray> = flow {
        val total = withContext(context.dispatchers.io) { store.originalSize(id.hash) }
        if (total <= 0L) throw ImageException("image not found: ${id.hash}")
        val chunk = config.pixelsChunkBytes
        var offset = 0L
        while (offset < total) {
            val length = minOf(chunk.toLong(), total - offset)
            val bytes = withContext(context.dispatchers.io) {
                store.readOriginalRange(id.hash, offset, length)
            } ?: throw ImageException("image not found: ${id.hash}")
            emit(bytes)
            offset += bytes.size
        }
    }

    override suspend fun openPixels(id: ImageId): Flow<ByteArray> = flow {
        val data = decodeFull(id)
        val chunk = config.pixelsChunkBytes
        var offset = 0
        while (offset < data.pixels.size) {
            val next = minOf(offset + chunk, data.pixels.size)
            emit(data.pixels.copyOfRange(offset, next))
            offset = next
        }
    }

    override suspend fun readPixels(request: ImagePixelReadRequest): Flow<ByteArray> = flow {
        val data = decodeFull(request.id)
        val total = data.pixels.size.toLong()
        val start = request.offset
        val end = if (request.length < 0) total else start + request.length
        require(start in 0..total) { "offset out of range: $start" }
        require(end in start..total) { "length out of range: ${request.length}" }
        val chunk = config.pixelsChunkBytes
        var offset = start.toInt()
        val stop = end.toInt()
        while (offset < stop) {
            val next = minOf(offset + chunk, stop)
            emit(data.pixels.copyOfRange(offset, next))
            offset = next
        }
    }

    // ---------------------------------------------------------------- codec 注册表

    override suspend fun codecs(): List<ImageCodecInfo> =
        builtinInfos + liveRemotes().values.map { it.info }

    override suspend fun registerCodec(codec: ImageCodec): Boolean {
        val info = codec.info()
        if (info.id.isBlank() || info.formats.isEmpty()) return false
        registryMutex.withLock {
            if (info.id in builtinIds || info.id in remotes) return false
            if (info.formats.any { it in builtinFormats }) return false
            if (info.formats.any { format -> remotes.values.any { format in it.info.formats } }) return false
            remotes = remotes + (info.id to Remote(codec, info))
            return true
        }
    }

    override suspend fun unregisterCodec(id: String): Boolean = registryMutex.withLock {
        if (id in builtinIds) return false
        if (id !in remotes) return false
        remotes = remotes - id
        return true
    }

    // ---------------------------------------------------------------- 解码

    private suspend fun decodeFull(id: ImageId): ImageData {
        cache.get(id.hash)?.let {
            hits.addAndFetch(1)
            return it
        }
        misses.addAndFetch(1)
        val meta = requireMeta(id)
        val pixelBytes = meta.pixelByteCount()
        if (pixelBytes > Int.MAX_VALUE.toLong()) {
            throw ImageTooLargeException(
                "image ${meta.width}x${meta.height} = $pixelBytes pixel bytes exceeds the " +
                    "2 GiB single-buffer limit; use thumbnail / decodeScaled instead"
            )
        }
        val bytes = withContext(context.dispatchers.io) {
            store.readOriginal(id.hash) ?: throw ImageException("image not found: ${id.hash}")
        }
        val data = if (meta.format in builtinFormats) {
            decodeSlots.withPermit {
                withContext(context.dispatchers.io) { KeelImageCodec.decode(bytes, limits) }
            }
        } else {
            decodeRemote(meta, bytes)
        }
        cache.put(id.hash, data)
        return data
    }

    private suspend fun decodeScaled(id: ImageId, maxEdge: Int): ImageData {
        val meta = requireMeta(id)
        val bytes = withContext(context.dispatchers.io) {
            store.readOriginal(id.hash) ?: throw ImageException("image not found: ${id.hash}")
        }
        if (meta.format in builtinFormats) {
            return decodeSlots.withPermit {
                withContext(context.dispatchers.io) {
                    KeelImageCodec.decodeScaled(bytes, maxEdge, limits)
                }
            }
        }
        return ImageOps.thumbnail(decodeRemote(meta, bytes), maxEdge)
    }

    /** 远程 codec 目前按原尺寸解码，缩放由服务本地完成。 */
    private suspend fun decodeRemote(meta: ImageMeta, bytes: ByteArray): ImageData {
        val remote = remoteFor(meta.format)
            ?: throw ImageException("no codec registered for ${meta.format}")
        val expected = meta.width.toLong() * meta.height * 4
        // 跨插件参数需要 Worker 上的 handleOf；收集远程 Flow 也在 Worker 上，靠 shared stream 背压。
        val pixels = try {
            context.onWorker {
                collectBytes(
                    flow = remote.codec.decode(ByteSource(bytes)),
                    maxBytes = expected + 1,
                    description = "codec '${remote.info.id}' decode",
                )
            }
        } catch (e: Throwable) {
            if (e.isRemoteGone()) dropRemote(remote.info.id)
            throw e
        }
        if (pixels.size.toLong() != expected) {
            throw ImageException(
                "codec '${remote.info.id}' returned ${pixels.size} bytes, expected $expected"
            )
        }
        return ImageData(meta.width, meta.height, pixels, ImageFormat(meta.format))
    }

    private suspend fun encodeData(data: ImageData, format: String, quality: Int): ByteArray {
        require(quality in 1..100) { "quality must be in 1..100: $quality" }
        if (format in builtinFormats) {
            return KeelImageCodec.encode(data, ImageFormat(format), quality)
        }
        val remote = remoteFor(format)
            ?: throw ImageException("no codec registered for $format")
        if (!remote.info.canEncode) {
            throw ImageException("codec '${remote.info.id}' does not support encoding $format")
        }
        val maxBytes = config.maxInputBytes.coerceAtMost(Int.MAX_VALUE.toLong())
        val bytes = try {
            context.onWorker {
                collectBytes(
                    flow = remote.codec.encode(
                        PixelEncodeSource(
                            pixels = data.pixels,
                            pixelWidth = data.width,
                            pixelHeight = data.height,
                            pixelFormat = format,
                            pixelQuality = quality,
                        )
                    ),
                    maxBytes = maxBytes,
                    description = "codec '${remote.info.id}' encode",
                )
            }
        } catch (e: Throwable) {
            if (e.isRemoteGone()) dropRemote(remote.info.id)
            throw e
        }
        if (bytes.isEmpty()) throw ImageException("codec '${remote.info.id}' produced empty output")
        return bytes
    }

    private fun remoteFor(format: String): Remote? =
        remotes.values.firstOrNull { format in it.info.formats }

    private fun ImageMeta.pixelByteCount(): Long = width.toLong() * height * 4

    /**
     * 第三方插件停用后 Host 会回收它的共享句柄；代理调用会报 “shared object closed” /
     * “owner offline”。发现这类错误就把对应 codec 从注册表摘掉，后续请求走正常的
     * “no codec registered”，不必等插件自己回来注销。
     */
    private fun Throwable.isRemoteGone(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            val message = current.message.orEmpty()
            if ("shared object closed" in message || "shared object owner offline" in message) return true
            current = current.cause
        }
        return false
    }

    private suspend fun dropRemote(id: String) {
        registryMutex.withLock {
            if (id in remotes) {
                remotes = remotes - id
                Log.info("codec '$id' is gone, unregistered automatically", tag = "Image")
            }
        }
    }

    /** 列表时先探活，插件停用后无需重载图片服务也能看到干净的 codec 列表。 */
    private suspend fun liveRemotes(): Map<String, Remote> {
        val snapshot = remotes
        if (snapshot.isEmpty()) return snapshot
        val dead = context.onWorker {
            snapshot.values
                .filter { remote -> runCatching { remote.codec.info() }.isFailure }
                .map { it.info.id }
                .toSet()
        }
        if (dead.isEmpty()) return snapshot
        registryMutex.withLock { remotes = remotes.filterKeys { it !in dead } }
        return remotes
    }

    // ---------------------------------------------------------------- 元数据与工具

    private suspend fun loadMeta(hash: String): ImageMeta? = withContext(context.dispatchers.io) {
        store.readMeta(hash) ?: run {
            val bytes = store.readOriginal(hash) ?: return@withContext null
            val meta = KeelImageCodec.probe(bytes, config.defaultTimezoneOffsetMinutes).toMeta()
            store.writeMeta(hash, meta)
            meta
        }
    }

    private suspend fun requireMeta(id: ImageId): ImageMeta =
        loadMeta(id.hash) ?: throw ImageException("image not found: ${id.hash}")

    private fun ImageInfo.toMeta(): ImageMeta = ImageMeta(
        width = width,
        height = height,
        format = format.mime,
        animated = animated,
        frameCount = frameCount,
        orientation = exif?.orientation ?: 1,
        make = exif?.make,
        model = exif?.model,
        dateTime = exif?.dateTime,
        lens = exif?.lens,
        aperture = exif?.aperture,
        exposureTime = exif?.exposureTime,
        iso = exif?.iso,
        focalLengthMm = exif?.focalLengthMm,
        takenAtLocal = exif?.takenAtLocal,
        takenAtEpochMillis = exif?.takenAtEpochMillis,
        takenAtOffsetMinutes = exif?.takenAtOffsetMinutes,
        pixelWidth = exif?.pixelWidth,
        pixelHeight = exif?.pixelHeight,
        gpsLatitude = exif?.gpsLatitude,
        gpsLongitude = exif?.gpsLongitude,
        gpsAltitudeMeters = exif?.gpsAltitudeMeters,
    )

    // ---------------------------------------------------------------- HTTP 入口辅助

    internal fun maxInputBytes(): Int =
        config.maxInputBytes.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

    internal fun maxThumbEdge(): Int = config.maxThumbEdge

    internal suspend fun supportsEncode(format: String): Boolean =
        codecs().any { it.canEncode && format in it.formats }

    internal suspend fun originalSize(id: ImageId): Long? = withContext(context.dispatchers.io) {
        if (!store.exists(id.hash)) null else store.originalSize(id.hash)
    }

    internal suspend fun readOriginalRange(id: ImageId, offset: Long, length: Long): ByteArray? =
        withContext(context.dispatchers.io) { store.readOriginalRange(id.hash, offset, length) }

    private suspend fun collectBytes(
        flow: Flow<ByteArray>,
        maxBytes: Long,
        description: String,
    ): ByteArray {
        val chunks = mutableListOf<ByteArray>()
        var total = 0L
        flow.collect { chunk ->
            total += chunk.size
            if (total > maxBytes) throw ImageException("$description exceeded $maxBytes bytes")
            chunks += chunk
        }
        if (total > Int.MAX_VALUE.toLong()) {
            throw ImageException("$description exceeded the 2 GiB single-buffer limit")
        }
        val result = ByteArray(total.toInt())
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result
    }

    internal companion object {
        @Volatile
        private var current: ImageServiceImpl? = null

        /** 同插件内的本地入口（HTTP 控制器用）；跨插件请走 `@PublicApi` 代理。 */
        fun instance(): ImageServiceImpl =
            current ?: throw IllegalStateException("ImageService is not initialized")
    }
}
