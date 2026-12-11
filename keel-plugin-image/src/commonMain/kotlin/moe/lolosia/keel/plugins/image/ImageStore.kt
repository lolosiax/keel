package moe.lolosia.keel.plugins.image

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.plugins.image.api.dto.ImageMeta

/**
 * 内容寻址存储。
 *
 * ```text
 * <dataDir>/images/<hash>.bin     原始编码字节
 * <dataDir>/images/<hash>.meta    probe 结果（CBOR）
 * <dataDir>/images/thumbs/<hash>/<maxEdge>_<quality>.<ext>
 * ```
 */
internal class ImageStore(
    dataDir: String,
    /** 缩略图磁盘额度；<= 0 表示不淘汰。 */
    private val thumbnailQuotaBytes: Long = 0L,
) {

    private val root = "$dataDir/images"
    private val thumbs = "$root/thumbs"

    /** 只在写缩略图时串行扫描 / 淘汰；字节数是估算值，-1 表示需要重新扫描。 */
    private val trimMutex = Mutex()
    private var thumbnailBytes = -1L

    private class ThumbFile(val path: String, val size: Long, val modified: Long)

    init {
        ImageFs.mkdirs(root)
        ImageFs.mkdirs(thumbs)
    }

    fun exists(hash: String): Boolean = ImageFs.exists(originalPath(hash))

    fun readOriginal(hash: String): ByteArray? = ImageFs.readBytes(originalPath(hash))

    fun originalSize(hash: String): Long = ImageFs.fileSize(originalPath(hash))

    /** 读取原图的 `[offset, offset + length)`；Range 请求用。 */
    fun readOriginalRange(hash: String, offset: Long, length: Long): ByteArray? =
        ImageFs.readRange(originalPath(hash), offset, length)

    fun tempPath(token: String): String = "$root/$token.tmp"

    /** 流式 ingest 完成后把临时文件落到内容地址。 */
    fun commitTemp(hash: String, temp: String) {
        check(ImageFs.move(temp, originalPath(hash))) { "cannot commit image $hash" }
    }

    fun writeOriginal(hash: String, bytes: ByteArray) {
        ImageFs.writeAtomic(originalPath(hash), bytes)
    }

    fun readMeta(hash: String): ImageMeta? {
        val bytes = ImageFs.readBytes(metaPath(hash)) ?: return null
        return runCatching { ServiceWire.decode(ImageMeta.serializer(), bytes) }.getOrNull()
    }

    fun writeMeta(hash: String, meta: ImageMeta) {
        ImageFs.writeAtomic(metaPath(hash), ServiceWire.encode(ImageMeta.serializer(), meta))
    }

    fun thumbnailPath(
        hash: String,
        maxEdge: Int,
        quality: Int,
        format: String,
        pipeline: String = "",
    ): String {
        val suffix = if (pipeline.isEmpty()) "" else "_$pipeline"
        return "$thumbs/$hash/${maxEdge}_${quality}${suffix}.${extensionOf(format)}"
    }

    fun readThumbnail(
        hash: String,
        maxEdge: Int,
        quality: Int,
        format: String,
        pipeline: String = "",
    ): ByteArray? {
        val path = thumbnailPath(hash, maxEdge, quality, format, pipeline)
        val bytes = ImageFs.readBytes(path) ?: return null
        // 命中即刷新 mtime，让额度淘汰按“最近访问”而不是“最近写入”
        ImageFs.touch(path)
        return bytes
    }

    suspend fun writeThumbnail(
        hash: String,
        maxEdge: Int,
        quality: Int,
        format: String,
        bytes: ByteArray,
        pipeline: String = "",
    ) {
        val path = thumbnailPath(hash, maxEdge, quality, format, pipeline)
        ImageFs.mkdirs(path.substringBeforeLast('/'))
        val previous = ImageFs.fileSize(path)
        ImageFs.writeAtomic(path, bytes)
        if (thumbnailQuotaBytes <= 0L) return

        trimMutex.withLock {
            if (thumbnailBytes < 0L) {
                thumbnailBytes = listThumbnailFiles().sumOf { it.size }
            } else {
                thumbnailBytes = (thumbnailBytes + bytes.size - previous).coerceAtLeast(0L)
            }
            if (thumbnailBytes > thumbnailQuotaBytes) trimThumbnails()
        }
    }

    fun delete(hash: String) {
        ImageFs.delete(originalPath(hash))
        ImageFs.delete(metaPath(hash))
        ImageFs.deleteTree("$thumbs/$hash")
        // 少了一棵子树，下一次写入时重新扫描
        thumbnailBytes = -1L
    }

    private fun listThumbnailFiles(): List<ThumbFile> = buildList {
        for (hashDir in ImageFs.listNames(thumbs).orEmpty()) {
            val directory = "$thumbs/$hashDir"
            for (name in ImageFs.listNames(directory).orEmpty()) {
                val path = "$directory/$name"
                add(ThumbFile(path, ImageFs.fileSize(path), ImageFs.modifiedMillis(path)))
            }
        }
    }

    /** 按最近访问时间从旧到新删，直到回落到额度的 90%，避免每次写入都触发淘汰。 */
    private fun trimThumbnails() {
        val files = listThumbnailFiles()
        var total = files.sumOf { it.size }
        if (total > thumbnailQuotaBytes) {
            val target = thumbnailQuotaBytes - thumbnailQuotaBytes / 10
            for (file in files.sortedBy { it.modified }) {
                if (total <= target) break
                if (ImageFs.delete(file.path)) total -= file.size
            }
            // 顺手清掉空的 hash 目录
            for (hashDir in ImageFs.listNames(thumbs).orEmpty()) {
                val directory = "$thumbs/$hashDir"
                if (ImageFs.listNames(directory).orEmpty().isEmpty()) ImageFs.deleteTree(directory)
            }
        }
        thumbnailBytes = total
    }

    /** 原图数量与字节数；统计不是热路径，允许扫目录。 */
    fun originalStats(): Pair<Int, Long> {
        var count = 0
        var bytes = 0L
        ImageFs.listNames(root).orEmpty()
            .filter { it.endsWith(".bin") }
            .forEach { name ->
                count++
                bytes += ImageFs.fileSize("$root/$name")
            }
        return count to bytes
    }

    /** 缩略图数量与字节数。 */
    fun thumbnailStats(): Pair<Int, Long> {
        var count = 0
        var bytes = 0L
        for (hashDir in ImageFs.listNames(thumbs).orEmpty()) {
            val directory = "$thumbs/$hashDir"
            val names = ImageFs.listNames(directory).orEmpty()
            count += names.size
            for (name in names) bytes += ImageFs.fileSize("$directory/$name")
        }
        return count to bytes
    }

    private fun originalPath(hash: String): String = "$root/$hash.bin"

    private fun metaPath(hash: String): String = "$root/$hash.meta"

    private fun extensionOf(format: String): String = when (format) {
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "bin"
    }
}
