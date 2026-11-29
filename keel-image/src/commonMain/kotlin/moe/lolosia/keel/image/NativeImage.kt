package moe.lolosia.keel.image

// cinterop 的结构体在 common 侧会被降级成不透明类型，真正的实现放在目标源集
// （src/nativeInteropMain/kotlin，被三个 native 目标共享）。

internal expect fun nativeProbe(bytes: ByteArray, format: ImageFormat): ImageInfo

internal expect fun nativeDecode(bytes: ByteArray, format: ImageFormat): ImageData

/** 解码时按 DCT scaling 直接缩小，结果最长边可能仍大于 [maxEdge]。 */
internal expect fun nativeDecodeJpegScaled(bytes: ByteArray, maxEdge: Int): ImageData

/** WebP 解码器缩放；结果最长边不超过 [maxEdge]。 */
internal expect fun nativeDecodeWebpScaled(bytes: ByteArray, maxEdge: Int): ImageData

/** PNG 逐行 / 逐列抽样解码；结果最长边不超过 [maxEdge]，不会分配整幅原图。 */
internal expect fun nativeDecodePngScaled(bytes: ByteArray, maxEdge: Int): ImageData

internal expect fun nativeEncodePng(image: ImageData): ByteArray

/** [rgb] 是已合成到白底的 RGB8。 */
internal expect fun nativeEncodeJpeg(width: Int, height: Int, rgb: ByteArray, quality: Int): ByteArray

internal expect fun nativeEncodeWebp(image: ImageData, quality: Int): ByteArray
