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
import moe.lolosia.keel.plugins.image.api.dto.ImageCacheStats
import moe.lolosia.keel.plugins.image.api.dto.ImageCodecInfo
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
    private val store = ImageStore(context.dataDir)
    private val limits = DecodeLimits(maxPixels = config.maxPixels, maxDimension = config.maxDimension)
    private val cache = DecodedCache(config.decodedCacheBytes)
    private val decodeSlots = Semaphore(config.decodeConcurrency.coerceAtLeast(1))
    private val registryMutex = Mutex()

    private val hits = AtomicLong(0)
    private val misses = AtomicLong(0)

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
                val info = KeelImageCodec.probe(bytes)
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
        val bytes = ByteArray(size.toInt())
        var offset = 0
        withContext(context.dispatchers.io) {
            source.open(ImageReadRequest(offset = 0, length = size)).collect { chunk ->
                require(offset + chunk.size <= bytes.size) {
                    "source returned more than $size bytes"
                }
                chunk.copyInto(bytes, offset)
                offset += chunk.size
            }
        }
        require(offset == bytes.size) { "source ended early: $offset/$size" }
        return ingest(bytes)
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
        val quality = request.quality.coerceIn(1, 100)
        val cached = withContext(context.dispatchers.io) {
            store.readThumbnail(request.id.hash, request.maxEdge, quality, request.format)
        }
        if (cached != null) return cached

        val data = decodeScaled(request.id, request.maxEdge)
        val bytes = encodeData(data, request.format, quality)
        withContext(context.dispatchers.io) {
            store.writeThumbnail(request.id.hash, request.maxEdge, quality, request.format, bytes)
        }
        return bytes
    }

    override suspend fun pixelBytes(id: ImageId): Long {
        val meta = requireMeta(id)
        return meta.width.toLong() * meta.height * 4
    }

    override suspend fun openOriginal(id: ImageId): Flow<ByteArray> = flow {
        val bytes = withContext(context.dispatchers.io) {
            store.readOriginal(id.hash) ?: throw ImageException("image not found: ${id.hash}")
        }
        val chunk = config.pixelsChunkBytes
        var offset = 0
        while (offset < bytes.size) {
            val next = minOf(offset + chunk, bytes.size)
            emit(bytes.copyOfRange(offset, next))
            offset = next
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

    override suspend fun codecs(): List<ImageCodecInfo> = builtinInfos + remotes.values.map { it.info }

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
        val pixels = context.onWorker {
            collectBytes(
                flow = remote.codec.decode(ByteSource(bytes)),
                maxBytes = expected + 1,
                description = "codec '${remote.info.id}' decode",
            )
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
        if (format !in builtinFormats) {
            throw ImageException(
                "remote encoding is not supported yet: $format (built-ins: ${builtinFormats.joinToString()})"
            )
        }
        return KeelImageCodec.encode(data, ImageFormat(format), quality)
    }

    private fun remoteFor(format: String): Remote? =
        remotes.values.firstOrNull { format in it.info.formats }

    // ---------------------------------------------------------------- 元数据与工具

    private suspend fun loadMeta(hash: String): ImageMeta? = withContext(context.dispatchers.io) {
        store.readMeta(hash) ?: run {
            val bytes = store.readOriginal(hash) ?: return@withContext null
            val meta = KeelImageCodec.probe(bytes).toMeta()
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
    )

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
