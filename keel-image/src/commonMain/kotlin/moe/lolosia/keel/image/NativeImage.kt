package moe.lolosia.keel.image

// cinterop 的结构体在 common 侧会被降级成不透明类型，真正的实现放在目标源集
// （src/nativeInteropMain/kotlin，被三个 native 目标共享）。

internal expect fun nativeProbe(bytes: ByteArray, format: ImageFormat): ImageInfo

internal expect fun nativeDecode(bytes: ByteArray, format: ImageFormat): ImageData

/** 解码时按 DCT scaling 直接缩小，结果最长边可能仍大于 [maxEdge]。 */
internal expect fun nativeDecodeJpegScaled(bytes: ByteArray, maxEdge: Int): ImageData
