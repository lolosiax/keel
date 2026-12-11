package moe.lolosia.keel.image

import kotlin.concurrent.Volatile

/**
 * 一种或多种图像格式的编解码实现。
 *
 * 内置实现由 [ImageCodecs] 预先注册；第三方可以按同样方式注册新格式，
 * 或用自己的 id + `replace = true` 替换内置实现。
 *
 * Kotlin/Native 没有 ServiceLoader 与反射，注册必须在多线程解码开始前显式调用。
 * 每个插件 / Host 都是独立运行时，[ImageCodecs] 的注册表也各自一份，
 * 跨插件不会共享注册结果。
 */
interface ImageCodecProvider {

    /** 注册表内的唯一 id；内置为 `png` / `jpeg` / `webp` / `gif`。 */
    val id: String

    /** 本实现负责的格式；[ImageCodec.encode] 按此分派。 */
    val formats: List<ImageFormat>

    /** 是否支持编码；只解不编的格式（GIF）返回 false。 */
    val canEncode: Boolean get() = true

    /**
     * 只读头部，不分配像素。
     *
     * 不是本实现的格式返回 null；认出格式但内容损坏时抛 [ImageException]。
     */
    fun probe(bytes: ByteArray): ImageInfo?

    /** 全尺寸解码；返回未按 EXIF orientation 摆正的像素。 */
    fun decode(bytes: ByteArray, limits: DecodeLimits): ImageData

    /**
     * 解码时直接缩放到最长边不超过 [maxEdge]。
     *
     * 不支持时返回 null，[ImageCodec.decodeScaled] 会回退到
     * [decode] + [ImageOps.thumbnail]。
     */
    fun decodeScaled(bytes: ByteArray, maxEdge: Int, limits: DecodeLimits): ImageData? = null

    /** 编码；不支持目标格式时返回 null。 */
    fun encode(image: ImageData, format: ImageFormat, quality: Int): ByteArray? = null
}

/**
 * 全局 codec 注册表。
 *
 * 解码路径读取不可变快照，不加锁；写操作换掉快照引用。
 * 约定只在启动阶段注册 / 注销，运行中的解码不受影响。
 */
object ImageCodecs {

    @Volatile
    private var snapshot: List<ImageCodecProvider> = listOf(PngCodec, JpegCodec, WebpCodec, GifCodec)

    /** 当前注册表快照；内置在前，第三方按注册顺序追加。 */
    fun providers(): List<ImageCodecProvider> = snapshot

    /**
     * 注册实现。
     *
     * @param replace id 已存在时是否覆盖；默认拒绝重复 id。
     */
    fun register(provider: ImageCodecProvider, replace: Boolean = false) {
        require(provider.id.isNotBlank()) { "codec provider id must not be blank" }
        require(provider.formats.isNotEmpty()) { "codec provider '${provider.id}' declares no formats" }

        val current = snapshot
        val index = current.indexOfFirst { it.id == provider.id }
        if (index >= 0 && !replace) {
            throw IllegalArgumentException("codec provider '${provider.id}' is already registered")
        }
        val next = current.toMutableList()
        if (index >= 0) next[index] = provider else next += provider
        snapshot = next
    }

    /** 按 id 注销；返回是否真的移除了。内置实现同样可以注销。 */
    fun unregister(id: String): Boolean {
        val current = snapshot
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) return false
        snapshot = next
        return true
    }

    internal fun resolve(format: ImageFormat): ImageCodecProvider? =
        snapshot.firstOrNull { provider -> provider.formats.any { it == format } }
}
