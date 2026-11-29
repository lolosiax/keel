package moe.lolosia.keel.image

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cValue
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import moe.lolosia.keel.thirdparty.jpeg.TJINIT
import moe.lolosia.keel.thirdparty.jpeg.TJPARAM
import moe.lolosia.keel.thirdparty.jpeg.TJPF_RGBA
import moe.lolosia.keel.thirdparty.jpeg.tj3Decompress8
import moe.lolosia.keel.thirdparty.jpeg.tj3DecompressHeader
import moe.lolosia.keel.thirdparty.jpeg.tj3Destroy
import moe.lolosia.keel.thirdparty.jpeg.tj3Get
import moe.lolosia.keel.thirdparty.jpeg.tj3GetErrorStr
import moe.lolosia.keel.thirdparty.jpeg.tj3Init
import moe.lolosia.keel.thirdparty.jpeg.tj3SetScalingFactor
import moe.lolosia.keel.thirdparty.jpeg.tjscalingfactor
import moe.lolosia.keel.thirdparty.png.PNG_FORMAT_RGBA
import moe.lolosia.keel.thirdparty.png.PNG_IMAGE_VERSION
import moe.lolosia.keel.thirdparty.png.png_image
import moe.lolosia.keel.thirdparty.png.png_image_begin_read_from_memory
import moe.lolosia.keel.thirdparty.png.png_image_finish_read
import moe.lolosia.keel.thirdparty.png.png_image_free

internal actual fun nativeProbe(bytes: ByteArray, format: ImageFormat): ImageInfo = when (format) {
    ImageFormat.PNG -> pngProbe(bytes)
    ImageFormat.JPEG -> jpegProbe(bytes)
    else -> throw ImageException("$format is not supported yet")
}

internal actual fun nativeDecode(bytes: ByteArray, format: ImageFormat): ImageData = when (format) {
    ImageFormat.PNG -> pngDecode(bytes)
    ImageFormat.JPEG -> jpegDecodeScaled(bytes, maxEdge = Int.MAX_VALUE)
    else -> throw ImageException("$format is not supported yet")
}

internal actual fun nativeDecodeJpegScaled(bytes: ByteArray, maxEdge: Int): ImageData =
    jpegDecodeScaled(bytes, maxEdge)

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

private fun readJpegHeader(handle: COpaquePointer?, bytes: ByteArray) {
    val ok = bytes.usePinned { pinned ->
        tj3DecompressHeader(handle, pinned.addressOf(0).reinterpret(), bytes.size.convert())
    }
    if (ok != 0) throw ImageException("JPEG header error: ${jpegError(handle)}")
}

private fun jpegError(handle: COpaquePointer?): String =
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
