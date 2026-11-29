package moe.lolosia.keel.image

import kotlinx.cinterop.*
import moe.lolosia.keel.thirdparty.jpeg.TJINIT
import moe.lolosia.keel.thirdparty.jpeg.TJSAMP_420
import moe.lolosia.keel.thirdparty.jpeg.TJPARAM
import moe.lolosia.keel.thirdparty.jpeg.TJPF_RGB
import moe.lolosia.keel.thirdparty.jpeg.TJPF_RGBA
import moe.lolosia.keel.thirdparty.jpeg.tj3Compress8
import moe.lolosia.keel.thirdparty.jpeg.tj3Decompress8
import moe.lolosia.keel.thirdparty.jpeg.tj3DecompressHeader
import moe.lolosia.keel.thirdparty.jpeg.tj3Destroy
import moe.lolosia.keel.thirdparty.jpeg.tj3Free
import moe.lolosia.keel.thirdparty.jpeg.tj3Get
import moe.lolosia.keel.thirdparty.jpeg.tj3GetErrorStr
import moe.lolosia.keel.thirdparty.jpeg.tj3Init
import moe.lolosia.keel.thirdparty.jpeg.tj3Set
import moe.lolosia.keel.thirdparty.jpeg.tj3SetScalingFactor
import moe.lolosia.keel.thirdparty.jpeg.tjscalingfactor
import moe.lolosia.keel.thirdparty.png.PNG_FORMAT_RGBA
import moe.lolosia.keel.thirdparty.png.PNG_IMAGE_VERSION
import moe.lolosia.keel.thirdparty.pngscale.keel_png_decode_scaled
import moe.lolosia.keel.thirdparty.pngscale.keel_png_free
import moe.lolosia.keel.thirdparty.png.png_image
import moe.lolosia.keel.thirdparty.png.png_image_begin_read_from_memory
import moe.lolosia.keel.thirdparty.png.png_image_finish_read
import moe.lolosia.keel.thirdparty.png.png_image_free
import moe.lolosia.keel.thirdparty.png.png_image_write_to_memory
import moe.lolosia.keel.thirdparty.webp.MODE_RGBA
import moe.lolosia.keel.thirdparty.webp.VP8_STATUS_OK
import moe.lolosia.keel.thirdparty.webp.WebPDecode
import moe.lolosia.keel.thirdparty.webp.WebPDecodeRGBAInto
import moe.lolosia.keel.thirdparty.webp.WebPDecoderConfig
import moe.lolosia.keel.thirdparty.webp.WebPEncodeLosslessRGBA
import moe.lolosia.keel.thirdparty.webp.WebPEncodeRGBA
import moe.lolosia.keel.thirdparty.webp.WebPFree
import moe.lolosia.keel.thirdparty.webp.WebPFreeDecBuffer
import moe.lolosia.keel.thirdparty.webp.WebPGetInfo
import moe.lolosia.keel.thirdparty.webp.WebPInitDecoderConfig

internal actual fun nativeProbe(bytes: ByteArray, format: ImageFormat): ImageInfo = when (format) {
    ImageFormat.PNG -> pngProbe(bytes)
    ImageFormat.JPEG -> jpegProbe(bytes)
    ImageFormat.WEBP -> webpProbe(bytes)
    else -> throw ImageException("$format is not supported yet")
}

internal actual fun nativeDecode(bytes: ByteArray, format: ImageFormat): ImageData = when (format) {
    ImageFormat.PNG -> pngDecode(bytes)
    ImageFormat.JPEG -> jpegDecodeScaled(bytes, maxEdge = Int.MAX_VALUE)
    ImageFormat.WEBP -> webpDecode(bytes)
    else -> throw ImageException("$format is not supported yet")
}

internal actual fun nativeDecodeJpegScaled(bytes: ByteArray, maxEdge: Int): ImageData =
    jpegDecodeScaled(bytes, maxEdge)

internal actual fun nativeDecodeWebpScaled(bytes: ByteArray, maxEdge: Int): ImageData = memScoped {
    val width = alloc<IntVar>()
    val height = alloc<IntVar>()
    val header = bytes.usePinned { pinned ->
        WebPGetInfo(pinned.addressOf(0).reinterpret(), bytes.size.convert(), width.ptr, height.ptr)
    }
    if (header == 0) throw ImageException("WebP header error")
    val w = width.value
    val h = height.value
    if (w <= 0 || h <= 0) throw ImageException("invalid WebP size ${w}x$h")
    val longest = maxOf(w, h)
    if (longest <= maxEdge) return@memScoped webpDecode(bytes)

    val scale = maxEdge.toDouble() / longest
    val targetWidth = maxOf(1, (w * scale).toInt())
    val targetHeight = maxOf(1, (h * scale).toInt())

    val config = alloc<WebPDecoderConfig>()
    if (WebPInitDecoderConfig(config.ptr) == 0) {
        throw ImageException("WebP decoder config init failed")
    }
    config.options.use_scaling = 1
    config.options.scaled_width = targetWidth
    config.options.scaled_height = targetHeight
    config.output.colorspace = MODE_RGBA

    val status = bytes.usePinned { pinned ->
        WebPDecode(pinned.addressOf(0).reinterpret(), bytes.size.convert(), config.ptr)
    }
    if (status != VP8_STATUS_OK) throw ImageException("WebP scaled decode failed: $status")

    try {
        val buffer = config.output.u.RGBA
        val stride = buffer.stride
        val source = buffer.rgba ?: throw ImageException("WebP scaled decode returned no pixels")
        val pixels = ByteArray(targetWidth * targetHeight * 4)
        var out = 0
        for (y in 0 until targetHeight) {
            for (x in 0 until targetWidth * 4) {
                pixels[out++] = source[y * stride + x].toByte()
            }
        }
        ImageData(targetWidth, targetHeight, pixels, ImageFormat.WEBP)
    } finally {
        WebPFreeDecBuffer(config.output.ptr)
    }
}

internal actual fun nativeDecodePngScaled(bytes: ByteArray, maxEdge: Int): ImageData = memScoped {
    val pixels = alloc<CPointerVar<UByteVar>>()
    val width = alloc<IntVar>()
    val height = alloc<IntVar>()
    val error = allocArray<ByteVar>(PngScaleErrorSize)
    val status = bytes.usePinned { pinned ->
        keel_png_decode_scaled(
            data = pinned.addressOf(0).reinterpret(),
            size = bytes.size.convert(),
            max_edge = maxEdge,
            out_pixels = pixels.ptr,
            out_width = width.ptr,
            out_height = height.ptr,
            error = error,
            error_size = PngScaleErrorSize.convert(),
        )
    }
    if (status != 0) {
        throw ImageException("PNG scaled decode failed: ${error.toKString()}")
    }
    val buffer = pixels.value ?: throw ImageException("PNG scaled decode returned no pixels")
    try {
        val w = width.value
        val h = height.value
        if (w <= 0 || h <= 0) throw ImageException("invalid PNG scaled size ${w}x$h")
        ImageData(w, h, buffer.readBytes(w * h * 4), ImageFormat.PNG)
    } finally {
        keel_png_free(buffer)
    }
}

/** 与 C 侧 `KEEL_PNG_ERROR_SIZE` 一致。 */
private const val PngScaleErrorSize = 256

// ---------------------------------------------------------------- PNG

private fun pngProbe(bytes: ByteArray): ImageInfo = memScoped {
    val image = alloc<png_image>()
    image.opaque = null
    image.version = PNG_IMAGE_VERSION.convert()
    image.width = 0u
    image.height = 0u
    image.format = 0u
    image.flags = 0u
    image.colormap_entries = 0u
    image.warning_or_error = 0u
    try {
        val ok = bytes.usePinned { pinned ->
            png_image_begin_read_from_memory(image.ptr, pinned.addressOf(0), bytes.size.convert())
        }
        if (ok == 0) throw ImageException("PNG header error: ${image.message.toKString()}")
        val width = image.width.toInt()
        val height = image.height.toInt()
        if (width <= 0 || height <= 0) throw ImageException("invalid PNG size ${width}x$height")
        ImageInfo(width = width, height = height, format = ImageFormat.PNG)
    } finally {
        png_image_free(image.ptr)
    }
}

private fun pngDecode(bytes: ByteArray): ImageData = memScoped {
    val image = alloc<png_image>()
    image.opaque = null
    image.version = PNG_IMAGE_VERSION.convert()
    image.width = 0u
    image.height = 0u
    image.format = 0u
    image.flags = 0u
    image.colormap_entries = 0u
    image.warning_or_error = 0u
    try {
        val header = bytes.usePinned { pinned ->
            png_image_begin_read_from_memory(image.ptr, pinned.addressOf(0), bytes.size.convert())
        }
        if (header == 0) throw ImageException("PNG header error: ${image.message.toKString()}")

        val width = image.width.toInt()
        val height = image.height.toInt()
        if (width <= 0 || height <= 0) throw ImageException("invalid PNG size ${width}x$height")

        // 简化接口会把调色板 / 16-bit / 灰度统一转成 8-bit RGBA
        image.format = PNG_FORMAT_RGBA.convert()
        val pixels = ByteArray(width * height * 4)
        val ok = pixels.usePinned { pinned ->
            png_image_finish_read(image.ptr, null, pinned.addressOf(0), 0, null)
        }
        if (ok == 0) throw ImageException("PNG decode failed: ${image.message.toKString()}")
        ImageData(width, height, pixels, ImageFormat.PNG)
    } finally {
        png_image_free(image.ptr)
    }
}

internal actual fun nativeEncodePng(image: ImageData): ByteArray {
    val pixels = image.pixels
    return pixels.usePinned { pinned ->
        val buffer = pinned.addressOf(0)
        val size = memScoped {
            val bytes = alloc<ULongVar>()
            val ok = pngWrite(image.width, image.height, buffer, null, bytes.ptr)
            if (ok == 0) throw ImageException("PNG encode failed")
            bytes.value.toLong()
        }
        if (size <= 0 || size > Int.MAX_VALUE) throw ImageException("PNG encode produced invalid size $size")

        val output = ByteArray(size.toInt())
        val written = memScoped {
            val bytes = alloc<ULongVar>()
            bytes.value = size.convert()
            val ok = output.usePinned { target ->
                pngWrite(image.width, image.height, buffer, target.addressOf(0), bytes.ptr)
            }
            if (ok == 0) throw ImageException("PNG encode failed")
            bytes.value.toLong()
        }
        if (written.toInt() == output.size) output else output.copyOf(written.toInt())
    }
}

private fun pngWrite(
    width: Int,
    height: Int,
    buffer: CValuesRef<*>?,
    memory: CValuesRef<*>?,
    size: CPointer<ULongVar>,
): Int = memScoped {
    val image = alloc<png_image>()
    image.opaque = null
    image.version = PNG_IMAGE_VERSION.convert()
    image.width = width.convert()
    image.height = height.convert()
    image.format = PNG_FORMAT_RGBA
    image.flags = 0u
    image.colormap_entries = 0u
    image.warning_or_error = 0u
    val ok = png_image_write_to_memory(image.ptr, memory, size, 0, buffer, 0, null)
    if (ok == 0) throw ImageException("PNG encode failed: ${image.message.toKString()}")
    ok
}

// ---------------------------------------------------------------- JPEG

private fun jpegProbe(bytes: ByteArray): ImageInfo {
    val handle = tj3Init(TJINIT.TJINIT_DECOMPRESS.value.toInt())
        ?: throw ImageException("failed to initialize TurboJPEG")
    try {
        readJpegHeader(handle, bytes)
        val width = tj3Get(handle, TJPARAM.TJPARAM_JPEGWIDTH.value.toInt())
        val height = tj3Get(handle, TJPARAM.TJPARAM_JPEGHEIGHT.value.toInt())
        if (width <= 0 || height <= 0) throw ImageException("invalid JPEG size ${width}x$height")
        return ImageInfo(width = width, height = height, format = ImageFormat.JPEG)
    } finally {
        tj3Destroy(handle)
    }
}

private fun jpegDecodeScaled(bytes: ByteArray, maxEdge: Int): ImageData {
    val handle = tj3Init(TJINIT.TJINIT_DECOMPRESS.value.toInt())
        ?: throw ImageException("failed to initialize TurboJPEG")
    try {
        readJpegHeader(handle, bytes)
        val width = tj3Get(handle, TJPARAM.TJPARAM_JPEGWIDTH.value.toInt())
        val height = tj3Get(handle, TJPARAM.TJPARAM_JPEGHEIGHT.value.toInt())
        if (width <= 0 || height <= 0) throw ImageException("invalid JPEG size ${width}x$height")

        val denominator = jpegScaleDenominator(maxOf(width, height), maxEdge)
        if (denominator != 1) {
            val factor = cValue<tjscalingfactor> {
                num = 1
                denom = denominator
            }
            if (tj3SetScalingFactor(handle, factor) != 0) {
                throw ImageException("JPEG scaling failed: ${jpegError(handle)}")
            }
        }

        val scaledWidth = (width + denominator - 1) / denominator
        val scaledHeight = (height + denominator - 1) / denominator
        val pixels = ByteArray(scaledWidth * scaledHeight * 4)
        bytes.usePinned { source ->
            pixels.usePinned { target ->
                val ok = tj3Decompress8(
                    handle = handle,
                    jpegBuf = source.addressOf(0).reinterpret(),
                    jpegSize = bytes.size.convert(),
                    dstBuf = target.addressOf(0).reinterpret(),
                    pitch = scaledWidth * 4,
                    pixelFormat = TJPF_RGBA,
                )
                if (ok != 0) throw ImageException("JPEG decode failed: ${jpegError(handle)}")
            }
        }
        return ImageData(scaledWidth, scaledHeight, pixels, ImageFormat.JPEG)
    } finally {
        tj3Destroy(handle)
    }
}

internal actual fun nativeEncodeJpeg(width: Int, height: Int, rgb: ByteArray, quality: Int): ByteArray {
    val handle = tj3Init(TJINIT.TJINIT_COMPRESS.value.toInt())
        ?: throw ImageException("failed to initialize TurboJPEG")
    try {
        if (tj3Set(handle, TJPARAM.TJPARAM_SUBSAMP.value.toInt(), TJSAMP_420) != 0) {
            throw ImageException("JPEG subsampling rejected: ${jpegError(handle)}")
        }
        if (tj3Set(handle, TJPARAM.TJPARAM_QUALITY.value.toInt(), quality) != 0) {
            throw ImageException("JPEG quality rejected: ${jpegError(handle)}")
        }
        return memScoped {
            val output = alloc<CPointerVar<UByteVar>>()
            val size = alloc<ULongVar>()
            val ok = rgb.usePinned { source ->
                tj3Compress8(
                    handle = handle,
                    srcBuf = source.addressOf(0).reinterpret(),
                    width = width,
                    pitch = width * 3,
                    height = height,
                    pixelFormat = TJPF_RGB,
                    jpegBuf = output.ptr,
                    jpegSize = size.ptr,
                )
            }
            if (ok != 0) throw ImageException("JPEG encode failed: ${jpegError(handle)}")
            val pointer = output.value ?: throw ImageException("JPEG encode returned no data")
            try {
                pointer.reinterpret<kotlinx.cinterop.ByteVar>().readBytes(size.value.toInt())
            } finally {
                tj3Free(pointer)
            }
        }
    } finally {
        tj3Destroy(handle)
    }
}

private fun readJpegHeader(handle: CPointer<out kotlinx.cinterop.CPointed>?, bytes: ByteArray) {
    val ok = bytes.usePinned { pinned ->
        tj3DecompressHeader(handle, pinned.addressOf(0).reinterpret(), bytes.size.convert())
    }
    if (ok != 0) throw ImageException("JPEG header error: ${jpegError(handle)}")
}

private fun jpegError(handle: CPointer<out kotlinx.cinterop.CPointed>?): String =
    tj3GetErrorStr(handle)?.toKString() ?: "unknown TurboJPEG error"

/**
 * DCT 缩放只支持 1/1、1/2、1/4、1/8。
 * 选择“缩得最少但结果仍不小于 maxEdge”的档位，剩下的差额交给 thumbnail 精确缩。
 */
private fun jpegScaleDenominator(longestEdge: Int, maxEdge: Int): Int {
    if (maxEdge >= longestEdge) return 1
    for (denominator in intArrayOf(8, 4, 2, 1)) {
        val scaled = (longestEdge + denominator - 1) / denominator
        if (scaled >= maxEdge) return denominator
    }
    return 8
}

// ---------------------------------------------------------------- WebP

private fun webpProbe(bytes: ByteArray): ImageInfo = memScoped {
    val width = alloc<IntVar>()
    val height = alloc<IntVar>()
    val ok = bytes.usePinned { pinned ->
        WebPGetInfo(pinned.addressOf(0).reinterpret(), bytes.size.convert(), width.ptr, height.ptr)
    }
    if (ok == 0) throw ImageException("WebP header error")
    if (width.value <= 0 || height.value <= 0) {
        throw ImageException("invalid WebP size ${width.value}x${height.value}")
    }
    ImageInfo(width = width.value, height = height.value, format = ImageFormat.WEBP)
}

private fun webpDecode(bytes: ByteArray): ImageData = memScoped {
    val width = alloc<IntVar>()
    val height = alloc<IntVar>()
    val header = bytes.usePinned { pinned ->
        WebPGetInfo(pinned.addressOf(0).reinterpret(), bytes.size.convert(), width.ptr, height.ptr)
    }
    if (header == 0) throw ImageException("WebP header error")
    val w = width.value
    val h = height.value
    if (w <= 0 || h <= 0) throw ImageException("invalid WebP size ${w}x$h")

    val pixels = ByteArray(w * h * 4)
    val decoded = bytes.usePinned { source ->
        pixels.usePinned { target ->
            WebPDecodeRGBAInto(
                data = source.addressOf(0).reinterpret(),
                data_size = bytes.size.convert(),
                output_buffer = target.addressOf(0).reinterpret(),
                output_buffer_size = pixels.size.convert(),
                output_stride = w * 4,
            )
        }
    } ?: throw ImageException("WebP decode failed")
    ImageData(w, h, pixels, ImageFormat.WEBP)
}

internal actual fun nativeEncodeWebp(image: ImageData, quality: Int): ByteArray {
    val pixels = image.pixels
    return pixels.usePinned { source ->
        memScoped {
            val output = alloc<CPointerVar<UByteVar>>()
            // quality = 100 走无损，方便调用方做真正无损的往返
            val size = if (quality >= 100) {
                WebPEncodeLosslessRGBA(
                    rgba = source.addressOf(0).reinterpret(),
                    width = image.width,
                    height = image.height,
                    stride = image.width * 4,
                    output = output.ptr,
                )
            } else {
                WebPEncodeRGBA(
                    rgba = source.addressOf(0).reinterpret(),
                    width = image.width,
                    height = image.height,
                    stride = image.width * 4,
                    quality_factor = quality.toFloat(),
                    output = output.ptr,
                )
            }
            if (size == 0uL) throw ImageException("WebP encode failed")
            val pointer = output.value ?: throw ImageException("WebP encode returned no data")
            try {
                pointer.reinterpret<kotlinx.cinterop.ByteVar>().readBytes(size.toInt())
            } finally {
                WebPFree(pointer)
            }
        }
    }
}
