/**
 * JVM 调试回路的解码 / 编码实现：JDK 自带的 ImageIO。
 *
 * PNG / JPEG / GIF 由 JDK 提供；WebP 用 webp-imageio（JNI 绑定 libwebp，读 / 写都支持），
 * 与 Native 侧的 libwebp 行为保持一致（quality >= 100 走无损）。
 * 缩放靠 `setSourceSubsampling` 抽样解码，剩下的由 [ImageOps.thumbnail] 收尾。
 */
package moe.lolosia.keel.image

import com.luciad.imageio.webp.WebPImageReaderSpi
import com.luciad.imageio.webp.WebPImageWriterSpi
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.ImageWriteParam
import javax.imageio.ImageWriter
import javax.imageio.spi.IIORegistry
import javax.imageio.spi.IIOServiceProvider
import javax.imageio.spi.ImageReaderSpi
import javax.imageio.spi.ImageWriterSpi

/** WebP SPI 类名；用于在全局注册表里判重（热重载后旧实例来自别的 ClassLoader）。 */
private const val WEBP_READER_SPI_CLASS = "com.luciad.imageio.webp.WebPImageReaderSpi"
private const val WEBP_WRITER_SPI_CLASS = "com.luciad.imageio.webp.WebPImageWriterSpi"

internal actual fun nativeProbe(bytes: ByteArray, format: ImageFormat): ImageInfo =
    withReader(bytes, format) { reader ->
        val width = reader.getWidth(0)
        val height = reader.getHeight(0)
        if (width <= 0 || height <= 0) {
            throw ImageException("invalid ${format.mime} size ${width}x$height")
        }
        ImageInfo(width = width, height = height, format = format)
    }

internal actual fun nativeDecode(bytes: ByteArray, format: ImageFormat): ImageData {
    val image = withReader(bytes, format) { reader -> reader.read(0) }
    return image.toImageData(format)
}

internal actual fun nativeDecodeJpegScaled(bytes: ByteArray, maxEdge: Int): ImageData =
    decodeSubsampled(bytes, ImageFormat.JPEG, maxEdge)

internal actual fun nativeDecodePngScaled(bytes: ByteArray, maxEdge: Int): ImageData =
    decodeSubsampled(bytes, ImageFormat.PNG, maxEdge)

/** webp-imageio 的 reader 不做抽样解码，先解全图再缩到目标尺寸。 */
internal actual fun nativeDecodeWebpScaled(bytes: ByteArray, maxEdge: Int): ImageData =
    ImageOps.thumbnail(nativeDecode(bytes, ImageFormat.WEBP), maxEdge)

internal actual fun nativeEncodePng(image: ImageData): ByteArray {
    val out = ByteArrayOutputStream()
    if (!ImageIO.write(image.toBufferedImage(), "png", out)) {
        throw ImageException("JVM ImageIO has no PNG encoder")
    }
    return out.toByteArray()
}

/** [rgb] 是已合成到白底的 RGB8。 */
internal actual fun nativeEncodeJpeg(
    width: Int,
    height: Int,
    rgb: ByteArray,
    quality: Int,
): ByteArray {
    require(rgb.size == width * height * 3) {
        "rgb length ${rgb.size} != width * height * 3 (${width}x$height)"
    }
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    val row = IntArray(width)
    var offset = 0
    for (y in 0 until height) {
        for (x in 0 until width) {
            val r = rgb[offset].toInt() and 0xFF
            val g = rgb[offset + 1].toInt() and 0xFF
            val b = rgb[offset + 2].toInt() and 0xFF
            row[x] = (r shl 16) or (g shl 8) or b
            offset += 3
        }
        image.setRGB(0, y, width, 1, row, 0, width)
    }
    return writeJpeg(image, quality)
}

internal actual fun nativeEncodeWebp(image: ImageData, quality: Int): ByteArray {
    ensureWebpSupport(ImageFormat.WEBP)
    val writers = ImageIO.getImageWritersByFormatName("webp")
    if (!writers.hasNext()) throw ImageException("JVM ImageIO has no WebP encoder")
    val writer = writers.next()
    val out = ByteArrayOutputStream()
    try {
        val stream = ImageIO.createImageOutputStream(out)
            ?: throw ImageException("cannot open WebP output stream")
        stream.use {
            writer.output = it
            val param = writer.defaultWriteParam
            // 与 Native 一致：quality >= 100 走无损
            if (quality >= 100) {
                param.setCompressionType("Lossless")
            } else {
                param.setCompressionType("Lossy")
                param.setCompressionQuality(quality.coerceIn(1, 100) / 100f)
            }
            writer.write(null, IIOImage(image.toBufferedImage(), null, null), param)
        }
    } finally {
        writer.dispose()
    }
    return out.toByteArray()
}

// ---------------------------------------------------------------- ImageIO 辅助

/**
 * 把 webp-imageio 的 reader / writer 显式注册进 ImageIO 注册表。
 *
 * 注册表是 JVM 全局的，但 `ServiceLoader` 用的是系统 ClassLoader，看不见插件自己的
 * ClassLoader，所以不能依赖 jar 里的 `META-INF/services`，必须手动注册。
 * 原生库由 webp-imageio 自己从 jar 解压到临时目录再 `System.load`，在插件 ClassLoader 下可用。
 * 热重载会换新 ClassLoader，旧注册项留着（调试期可接受，不影响功能）。
 */
private val webpSupportReady: Unit by lazy {
    val registry = IIORegistry.getDefaultInstance()
    if (!registry.hasProvider(ImageReaderSpi::class.java, WEBP_READER_SPI_CLASS)) {
        registry.registerServiceProvider(WebPImageReaderSpi())
    }
    if (!registry.hasProvider(ImageWriterSpi::class.java, WEBP_WRITER_SPI_CLASS)) {
        registry.registerServiceProvider(WebPImageWriterSpi())
    }
}

private fun <T : IIOServiceProvider> IIORegistry.hasProvider(
    category: Class<T>,
    className: String,
): Boolean = getServiceProviders(category, true)
    .asSequence()
    .any { it.javaClass.name == className }

private fun ensureWebpSupport(format: ImageFormat) {
    if (format == ImageFormat.WEBP) webpSupportReady
}

private inline fun <T> withReader(
    bytes: ByteArray,
    format: ImageFormat,
    block: (ImageReader) -> T,
): T {
    ensureWebpSupport(format)
    val stream = ImageIO.createImageInputStream(ByteArrayInputStream(bytes))
        ?: throw ImageException("cannot open ${format.mime} stream")
    try {
        val readers = ImageIO.getImageReadersByMIMEType(format.mime)
        if (!readers.hasNext()) {
            throw ImageException("JVM ImageIO has no decoder for ${format.mime}")
        }
        val reader = readers.next()
        try {
            reader.setInput(stream, true, true)
            return block(reader)
        } finally {
            reader.dispose()
        }
    } finally {
        stream.close()
    }
}

/** 抽样解码：先按整数因子降采样，最终长边由调用方再收敛到 [maxEdge]。 */
private fun decodeSubsampled(bytes: ByteArray, format: ImageFormat, maxEdge: Int): ImageData =
    withReader(bytes, format) { reader ->
        val longest = maxOf(reader.getWidth(0), reader.getHeight(0))
        val param = reader.defaultReadParam
        if (maxEdge > 0 && maxEdge < longest) {
            val factor = ((longest + maxEdge - 1) / maxEdge).coerceAtLeast(1)
            if (factor > 1) param.setSourceSubsampling(factor, factor, 0, 0)
        }
        reader.read(0, param).toImageData(format)
    }

private fun BufferedImage.toImageData(format: ImageFormat): ImageData {
    val width = width
    val height = height
    val argb = if (type == BufferedImage.TYPE_INT_ARGB) {
        this
    } else {
        BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also { target ->
            val graphics = target.createGraphics()
            try {
                graphics.drawImage(this, 0, 0, null)
            } finally {
                graphics.dispose()
            }
        }
    }
    val row = IntArray(width)
    val pixels = ByteArray(width * height * 4)
    var out = 0
    for (y in 0 until height) {
        argb.getRGB(0, y, width, 1, row, 0, width)
        for (x in 0 until width) {
            val value = row[x]
            pixels[out++] = (value shr 16).toByte()
            pixels[out++] = (value shr 8).toByte()
            pixels[out++] = value.toByte()
            pixels[out++] = (value ushr 24).toByte()
        }
    }
    return ImageData(width, height, pixels, format)
}

private fun ImageData.toBufferedImage(): BufferedImage {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    val row = IntArray(width)
    var offset = 0
    for (y in 0 until height) {
        for (x in 0 until width) {
            val r = pixels[offset].toInt() and 0xFF
            val g = pixels[offset + 1].toInt() and 0xFF
            val b = pixels[offset + 2].toInt() and 0xFF
            val a = pixels[offset + 3].toInt() and 0xFF
            row[x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            offset += 4
        }
        image.setRGB(0, y, width, 1, row, 0, width)
    }
    return image
}

private fun writeJpeg(image: BufferedImage, quality: Int): ByteArray {
    val writers = ImageIO.getImageWritersByFormatName("jpeg")
    if (!writers.hasNext()) throw ImageException("JVM ImageIO has no JPEG encoder")
    val writer = writers.next()
    val out = ByteArrayOutputStream()
    try {
        val stream = ImageIO.createImageOutputStream(out)
            ?: throw ImageException("cannot open JPEG output stream")
        stream.use {
            writer.output = it
            val param = writer.defaultWriteParam
            param.compressionMode = ImageWriteParam.MODE_EXPLICIT
            param.compressionQuality = quality.coerceIn(1, 100) / 100f
            writer.write(null, IIOImage(image, null, null), param)
        }
    } finally {
        writer.dispose()
    }
    return out.toByteArray()
}
