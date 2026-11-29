package moe.lolosia.keel.plugins.image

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
internal class ImageStore(dataDir: String) {

    private val root = "$dataDir/images"
    private val thumbs = "$root/thumbs"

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
    ): ByteArray? = ImageFs.readBytes(thumbnailPath(hash, maxEdge, quality, format, pipeline))

    fun writeThumbnail(
        hash: String,
        maxEdge: Int,
        quality: Int,
        format: String,
        bytes: ByteArray,
        pipeline: String = "",
    ) {
        val path = thumbnailPath(hash, maxEdge, quality, format, pipeline)
        ImageFs.mkdirs(path.substringBeforeLast('/'))
        ImageFs.writeAtomic(path, bytes)
    }

    fun delete(hash: String) {
        ImageFs.delete(originalPath(hash))
        ImageFs.delete(metaPath(hash))
        ImageFs.deleteTree("$thumbs/$hash")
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
