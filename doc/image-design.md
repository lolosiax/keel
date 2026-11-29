# 图像能力：`keel-image` 与 `keel-plugin-image` 设计

> 状态：设计稿；P1–P3 已在 mingwX64 落地，HTTP / EXIF / Linux 打包已补齐（2026-11-29）。
> 下游业务需求与当前缺口的核对见 §10。
> 前置能力：`keel-thirdparty` 的 png / jpeg / webp / gif 静态库已可构建；
> `@PublicApi` 的跨运行时 `Flow<T>` 已落地（[public-api-design.md](public-api-design.md) §8.4）。
>
> 相关文档：
> - [thirdparty-licensing.md](thirdparty-licensing.md)：原生库工件、静态链接与许可
> - [public-api-design.md](public-api-design.md)：`@PublicApi`、共享句柄、`Flow<T>`
> - [classpath-design.md](classpath-design.md)：独立库 / Host 集成的分层先例
> - [roadmap.md](roadmap.md)：`modules/codecs` 的迁移去向

---

## 0. 结论

- **`keel-image`**：独立的 KMP / Kotlin-Native 库，**不依赖 `keel-api`**。
  它只做纯函数式的图像处理：探测、解码、编码、缩放、缩略图、EXIF；
  cinterop 把 png / jpeg / webp 的静态库嵌进 klib，Maven 消费方只加一行依赖；
  GIF 首帧由纯 Kotlin 解码（不链 giflib）。
- **`keel-plugin-image`**：常驻的**图片服务插件**，是图片对象的唯一 owner。
  它用 `@PublicApi` 暴露 `ImageService` / `Image` / `ImageResource`，
  按内容寻址持有原图、解码结果与缩略图；其他插件拿到的是代理与 `ImageKey`，不是像素。
- **不是 capability**：编解码是无状态纯函数，做成库最自然；服务插件本身已经做到
  “全进程一份 codec + 一份缓存”，不需要再引入 C ABI、`void*` 句柄与热替换复杂度。
  如果将来确实需要让 capability 统一持有 codec，再按 [capability-design.md](capability-design.md) 抽。
- **不做 `keel-image-full`**：对应 classpath 的先例不成立 —— classpath 的注册表在 Host，
  图片的 owner 是服务插件。对外只有 `keel-image`、`keel-plugin-image`，
  以及由 `api/` 生成的 `keel-plugin-image-api`。

---

## 1. 范围

### 做

- 解码 PNG / JPEG / WebP / GIF（v1 只取首帧）；
- 探测格式、宽高、动画标记；
- EXIF 方向（1–8）并输出“已摆正”的像素；
- 缩放、缩略图、裁剪、90° 旋转、水平/垂直翻转；
- 编码 PNG / JPEG / WebP；
- 内容寻址存储、解码 LRU、缩略图落盘、去重；
- 跨插件共享 `Image` 代理；
- 原始像素按需流式读取：`Flow<ByteArray>` / `ImageResource`；
- 解压炸弹与尺寸上限保护。

### 不做

- 视频、音频；
- v1 的动画帧序列（只解首帧，保留 `animated` 标记）；
- ICC 色彩管理（默认 sRGB，忽略 ICC profile）；
- 图片编辑历史、图层、滤镜 DSL；
- 把图片注册成 HTTP URL（服务契约不挂 URL）；
- `kind: capability` 的能力包形态。

---

## 2. 分层

```text
插件 A ── ctx.imageService (代理) ──┐
                                    │  @PublicApi
                                    ▼
                          keel-plugin-image（owner）
                            ├─ ImageService / Image / ImageResource 契约
                            ├─ 内容寻址存储 + 解码 LRU + 缩略图
                            └─ keel-image（纯库）
                                  ├─ cinterop: libpng / libjpeg-turbo
                                  └─ cinterop: libwebp / giflib

插件 B ── ImageKey / SharedRef ──────┘
```

| 工件 | 形态 | 依赖 | 内容 |
| --- | --- | --- | --- |
| `keel-image` | 独立 KMP klib | 无 `keel-api` | `ImageData`、`ImageCodec`、`ImageOps`、EXIF |
| `keel-plugin-image` | native 插件（`.keel`） | `keel-api` + `keel-image` | `@Singleton` 图片服务、缓存、存储 |
| `keel-plugin-image-api` | 生成的 api klib | `keel-api` | `ImageService` / `Image` / `ImageKey` 代理与访问器 |

消费方只依赖 `keel-plugin-image-api`，**不会把 codec 链进自己的 dylib**；
需要本地解码的插件才额外依赖 `keel-image`。

---

## 3. `keel-image` 库

### 3.1 公开 API

```kotlin
package moe.lolosia.keel.image

/** 用 MIME 标识；内置 PNG / JPEG / WEBP / GIF，第三方可注册新格式。 */
data class ImageFormat(val mime: String) {
    companion object {
        val PNG = ImageFormat("image/png")
        val JPEG = ImageFormat("image/jpeg")
        val WEBP = ImageFormat("image/webp")
        val GIF = ImageFormat("image/gif")
    }
}

/** RGBA8，行优先，左上原点，无行填充，长度 = width * height * 4；直通 alpha。 */
class ImageData(
    val width: Int,
    val height: Int,
    val pixels: ByteArray,
    val format: ImageFormat,
)

class ImageInfo(
    val width: Int,
    val height: Int,
    val format: ImageFormat,
    val animated: Boolean,
    val frameCount: Int,
    val exif: ExifInfo?,
)

class ExifInfo(
    val orientation: Int,      // 1..8；解码后像素已经摆正
    val make: String?,
    val model: String?,
    val dateTime: String?,
)

class DecodeLimits(
    val maxPixels: Long,
    val maxDimension: Int,
) {
    companion object {
        val Default = DecodeLimits(
            maxPixels = 32_000_000L,
            maxDimension = 16384,
        )
    }
}

class ImageException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 原图像素数超过 full-decode 上限；可以改用 decodeScaled / thumbnail。 */
class ImageTooLargeException(message: String) : ImageException(message)
```

```kotlin
object ImageCodec {
    fun probe(bytes: ByteArray): ImageInfo

    /** 全尺寸解码；源像素超过 limits.maxPixels 时抛 ImageTooLargeException。 */
    fun decode(bytes: ByteArray, limits: DecodeLimits = DecodeLimits.Default): ImageData

    /**
     * 解码时直接缩放到最长边不超过 [maxEdge]。
     *
     * 大图（例如 108MP）走这条路径。JPEG 用 DCT scaling，WebP 用 decoder scaling，
     * PNG 用自写 C 封装的逐行 / 逐列抽样，GIF 在 LZW 解码时按目标尺寸采样；
     * 都不需要先分配整幅原图。provider 不支持时仍会回退到完整解码 + thumbnail，
     * 源像素超过 `maxPixels` 则抛 [ImageTooLargeException]。
     */
    fun decodeScaled(
        bytes: ByteArray,
        maxEdge: Int,
        limits: DecodeLimits = DecodeLimits.Default,
    ): ImageData

    fun encode(image: ImageData, format: ImageFormat, quality: Int = 90): ByteArray
}

object ImageOps {
    fun resize(image: ImageData, width: Int, height: Int): ImageData
    fun thumbnail(image: ImageData, maxEdge: Int): ImageData
    fun crop(image: ImageData, x: Int, y: Int, width: Int, height: Int): ImageData
    fun rotate(image: ImageData, degrees: Int): ImageData
    fun flip(image: ImageData, horizontal: Boolean, vertical: Boolean): ImageData
}

/** 一种或多种图像格式的编解码实现。 */
interface ImageCodecProvider {
    val id: String
    val formats: List<ImageFormat>

    /** 不是本格式返回 null；认出格式但内容损坏时抛 ImageException。 */
    fun probe(bytes: ByteArray): ImageInfo?

    /** 返回未按 EXIF orientation 摆正的像素。 */
    fun decode(bytes: ByteArray, limits: DecodeLimits): ImageData

    /** 不支持时返回 null，由 ImageCodec.decodeScaled 回退到 decode + thumbnail。 */
    fun decodeScaled(bytes: ByteArray, maxEdge: Int, limits: DecodeLimits): ImageData? = null

    /** 不支持目标格式时返回 null。 */
    fun encode(image: ImageData, format: ImageFormat, quality: Int): ByteArray? = null
}

object ImageCodecs {
    fun providers(): List<ImageCodecProvider>
    fun register(provider: ImageCodecProvider, replace: Boolean = false)
    fun unregister(id: String): Boolean
}
```

- 库是**同步 API**：解码 / 编码是 CPU 密集操作，由调用方决定放在哪个 dispatcher。
- 公开面只有 Kotlin 类型；`CPointer`、`cinterop`、`UByteVar` 一律不出现在签名里。
- `probe` 只读头部，不分配像素；`decode` 先 probe 再校验上限，避免解压炸弹。
- `ImageData` 是不可变数据；`pixels` 由库分配，调用方不要原地修改。
- **开放注册表**：内置 provider 为 `png` / `jpeg` / `webp` / `gif`，按此顺序注册且内置在前；
  `ImageCodec.probe` 依次询问，第一个返回非 null 的命中，`decode` 复用同一次命中的 provider。
- 第三方实现 `ImageCodecProvider` 后，在启动阶段调用 `ImageCodecs.register`；
  `id` 重复默认抛 `IllegalArgumentException`，`replace = true` 覆盖同 id
  （想替换内置实现时复用其 id）。
- `encode` 按 `ImageFormat` 找 provider；`decodeScaled` 先问 provider，
  返回 null 时回退到 `decode` + `ImageOps.thumbnail`，回退路径仍受 `maxPixels` 约束。
- provider 抛出的非 `ImageException` 会被包成 `ImageException("codec '<id>' …")`，
  避免第三方实现的异常类型泄漏到调用方。
- **运行时边界**：Kotlin/Native 没有 `ServiceLoader` / 反射，注册必须显式调用；
  Host 与每个插件是独立运行时，注册表各自一份，不会跨插件共享。
  需要全进程统一 codec 时，由 owner 插件（如 `keel-plugin-image`）持有并注册。
- 注册表读取不可变快照、不加锁；写操作换掉快照引用，约定只在启动阶段注册 / 注销。
- EXIF 仍按内置容器解析：provider 的 `ImageInfo.exif` 优先，否则尝试
  JPEG APP1 / PNG `eXIf` / WebP `EXIF`；orientation 由 `ImageCodec` 应用到像素。

### 3.2 格式矩阵（v1）

| 格式 | 解码 | 编码 | 动画 | EXIF |
| --- | --- | --- | --- | --- |
| PNG | 是（8/16 bit、调色板 → RGBA8） | 是 | 否 | `eXIf` chunk |
| JPEG | 是（YCbCr → RGB，alpha=255） | 是（quality 1–100） | 否 | APP1 手动解析 |
| WebP | 是（有损 / 无损） | 是（quality 1–100） | 首帧 | RIFF `EXIF` chunk |
| GIF | 是（首帧） | 否 | 首帧 + `animated` 标记 | 无 |

`frameCount` 在 v1 的语义：静态图 = 1；动画图 = 0（未知，不为了计数而扫描全部帧）。

- **不用 libexif**：LGPL，按 [thirdparty-licensing.md](thirdparty-licensing.md) 只能动态分发；
  JPEG 的 APP1、PNG 的 `eXIf`、WebP 的 RIFF `EXIF` 都由 Kotlin 侧最小解析。
- `orientation` 在 `decode` 后应用到像素；`ExifInfo.orientation` 保留原始值。
- 编码默认**丢弃元数据**（隐私与体积），保留方向后的像素。
- JPEG 无 alpha：编码时在白底上合成；PNG / WebP 保留 alpha。
- GIF 只解码不编码；`encode(GIF, …)` 抛 `ImageException`。
- **扩展格式**：v1 的内置实现就是这四种；第三方可以注册任意 MIME（例如 AVIF / TIFF）。
  内置 provider 先用自己的魔数判断归属，不是自己的字节返回 null，
  不会抢走后续 provider 的输入。

### 3.3 尺寸、内存与安全

先看 108MP 的量级：`12000 × 9000 = 108,000,000` 像素。

| 项 | 内存量级 |
| --- | --- |
| RGBA8 输出（`ImageData`） | `432,000,000 B` ≈ **412 MiB** |
| RGB8 输出（JPEG 无 alpha） | `324 MB` ≈ 309 MiB |
| 16-bit RGBA（若保留 16-bit） | `864 MB` ≈ 824 MiB |
| EXIF 90° 旋转（源 + 目标） | ≈ **864 MB** |
| 渐进式 JPEG（系数 + 输出，估算） | ≈ **0.7–1.1 GB** |
| 有损 WebP（YUV + RGBA） | ≈ **0.6–0.7 GB** |
| 动画 GIF（`DGifSlurp` 整帧） | `N × 432 MB` |

- 上表是十进制 MB；还有分配器开销与 codec 临时缓冲，峰值可能更高；
- 渐进式 JPEG 的系数缓冲取决于子采样（4:2:0 / 4:4:4），4:4:4 会明显更大；
- 有损 WebP 的 YUV 平面约 1.5 B/px，alpha 再叠 108 MB；
- 动画 GIF 如果整帧 slurp，108MP × 多帧不可接受。

因此 `maxPixels = 32 MP` 的语义是 **full decode 的上限，不是对相机输出的限制**：

- 32MP RGBA8 = 128 MB；按 `concurrency = 2` 就是 256 MB 输出，再加 codec 临时缓冲；
  RK3566 如果内存紧张，应把 `image.maxPixels` 调到 16–24 MP，实测后定；
- 108MP 这类图**不 reject 上传**：`ingest` / `probe` / `meta` 只读头部；
  `thumbnail` / `resize` 走 `decodeScaled`；
- `decode` / `openPixels` / `resource` / `encode` 作用在“未缩放的 108MP 原图”上时，
  抛 `ImageTooLargeException`，错误信息里给出 `maxPixels` 与建议
  （先 `thumbnail` / `decodeScaled`）；
- `decodeScaled` 的内存 ≈ 输出像素数 × 4 + codec 临时缓冲：
  例如 256px 缩略图输出约 0.25 MB；JPEG 1/8 DCT scaling 的中间结果约 1.7MP（6.75 MB）；
- **渐进式 JPEG 是例外**：DCT scaling 只减小输出，系数缓冲仍可能按全尺寸分配；
  108MP 渐进式要单独限流，或接受 0.3–0.6 GB 的峰值。基准 JPEG / PNG / GIF 的
  scaled decode 才是有界的；WebP 要看有损 / 无损路径，需实测；
- `maxDimension = 16384` 仍是硬上限（防止异常头部）：108MP 的 12000×9000 可通过，
  200MP 的 16384×12288 也在边界内，再大就拒绝；
- `probe` 只读头部，不分配像素；库本身不持有全局解码缓存。

> 不把 `decode` 做成“超限就静默缩小”：那会让调用方误以为拿到的是全尺寸像素。
> 缩放是显式的 `decodeScaled` / `thumbnail`，语义清晰。

### 3.4 构建与分发

`keel-image/build.gradle.kts` 关键点：

```kotlin
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    id("moe.lolosia.keel.thirdparty")
    `maven-publish`
}

keel {
    thirdparty {
        library("png")
        library("jpeg")
        library("webp")
    }
}
```

- GIF 不进 cinterop：首帧解码（LZW、透明色、interlace）是纯 Kotlin 实现，
  避免 giflib 的 C 读回调在跨语言侧携带可变状态。

- `.def` 里必须写 `staticLibraries`（现有 4 个 def 已经是正确形态），
  这样 cinterop 会把 `.a` 嵌进 klib 的 `targets/<target>/included/`；
  消费方只加 klib 依赖，不需要再配 include / libraryPath。
- 目标：`mingwX64` / `linuxX64` / `linuxArm64`；
- 产物里随包带 `licenses/` 与 `THIRD-PARTY-NOTICES.md`；
  png / jpeg / webp / gif 都是宽松许可，静态链接允许。
- 仓库内开发用 `keel-thirdparty` 的 `stage*` 产物；独立消费用 Maven 上的 klib。

---

## 4. `keel-plugin-image` 服务插件

### 4.1 owner 模型

- 一个常驻的 native 插件，`id = "image"`，默认启用；
- 它是所有 `Image` 共享对象的 owner；业务插件只拿代理；
- 业务插件在 `plugin.json` 里声明 `requires: ["image"]`，Host 保证先启用；
- 服务的生命周期覆盖所有使用方：业务插件停用不会销毁图片；服务停用才会关闭全部句柄。

为什么不让生产者插件自己 owner：

- 生产者一停用，它产生的图片对所有使用方失效；
- 每个插件各自解码、各自缓存，去重和缩略图复用都做不到；
- 头像、文件预览这类图片的寿命明显长于上传请求所在的插件调用。

### 4.2 契约

```kotlin
@PublicApi
data class ImageId(val hash: String, val format: String)

@PublicApi
data class ImageMeta(
    val width: Int,
    val height: Int,
    val format: String,
    val animated: Boolean,
    val frameCount: Int,
    val orientation: Int,
    val make: String?,
    val model: String?,
    val dateTime: String?,
)

@PublicApi
data class ImageCacheStats(
    val originals: Int,
    val originalBytes: Long,
    val decoded: Int,
    val decodedBytes: Long,
    val thumbnails: Int,
    val thumbnailBytes: Long,
    val hits: Long,
    val misses: Long,
)

@PublicApi
data class ImageCodecInfo(
    val id: String,
    val formats: List<String>,      // MIME
    val canEncode: Boolean,
)

@PublicApi
data class ImageReadRequest(val offset: Long, val length: Long)   // length < 0 = 读到结尾

@PublicApi
data class ImageEncodeRequest(val id: ImageId, val format: String, val quality: Int)

@PublicApi
data class ImageThumbnailRequest(
    val id: ImageId,
    val maxEdge: Int,
    val format: String,
    val quality: Int,
)

@PublicApi
data class ImagePixelReadRequest(val id: ImageId, val offset: Long, val length: Long)

/** 分块输入源：输入流不能作为 Flow 参数，所以用共享对象承载。 */
@PublicApi
interface ImageSource {
    suspend fun size(): Long
    suspend fun open(request: ImageReadRequest): Flow<ByteArray>
}

/** 第三方解析器：只负责 probe / decode；编码仍由内置 codec 完成。 */
@PublicApi
interface ImageCodec {
    suspend fun info(): ImageCodecInfo
    suspend fun probe(source: ImageSource): ImageMeta?
    suspend fun decode(source: ImageSource): Flow<ByteArray>   // RGBA8
}

@PublicApi
interface ImageService {
    suspend fun ingest(bytes: ByteArray): ImageId
    suspend fun ingestFrom(source: ImageSource): ImageId
    suspend fun meta(id: ImageId): ImageMeta?
    suspend fun has(id: ImageId): Boolean
    suspend fun evict(id: ImageId)
    suspend fun stats(): ImageCacheStats

    suspend fun encode(request: ImageEncodeRequest): ByteArray
    suspend fun thumbnail(request: ImageThumbnailRequest): ByteArray

    suspend fun openOriginal(id: ImageId): Flow<ByteArray>
    suspend fun openPixels(id: ImageId): Flow<ByteArray>
    suspend fun pixelBytes(id: ImageId): Long
    suspend fun readPixels(request: ImagePixelReadRequest): Flow<ByteArray>

    suspend fun codecs(): List<ImageCodecInfo>
    suspend fun registerCodec(codec: ImageCodec): Boolean
    suspend fun unregisterCodec(id: String): Boolean
}
```

约束（由 `@PublicApi` 生成器保证）：

- 全部 `suspend fun`；接口不能有属性；
- `Flow` 只能作返回值；元素类型为 `ByteArray` 时走原始字节；
- **共享对象参数不能和值参数混用**，所以 `ImageCodec` 只有 `info()` / `probe(source)` /
  `decode(source)` 三个方法；解码参数走服务内部配置，目标格式编码暂不在远程契约里；
- `ImageId` / `ImageMeta` / `ImageCacheStats` / `ImageCodecInfo` / 请求 DTO 是值类型。
- `ImageMeta` 在 v1 基础上补充了镜头 / 曝光 / ISO / 焦距、归一化拍摄时间、EXIF 像素尺寸
  与 GPS 经纬度 / 海拔；字段清单见 §10.2。

实现侧：

- 服务是 `@Singleton class ImageServiceImpl(ctx: PluginContext) : ImageService`；
- v1 用 `ImageId` + 服务方法表达派生结果，**不提供 `Image` / `ImageResource` 代理**
  （代理形态保留到需要“把图片对象直接传给另一个插件”时再加）；
- `ingest` 只做 hash + probe，像素在第一次需要时解码，避免上传路径同步解大图；
- 内置四格式在服务进程内直接走 `keel-image`；其他 MIME 走
  `registerCodec` 注册的 `ImageCodec` 代理；
- 注册冲突（id 重复、MIME 与内置格式重复）返回 `false`；内置 codec 不可注销；
- 第三方 codec 的输入是 `ImageSource`（分块拉取），输出是 RGBA8 `Flow<ByteArray>`；
  缩放与编码仍在服务内完成，远程编码暂未接入；
- 跨插件参数需要 Worker 上的 `handleOf`，服务用 `ctx.onWorker` 包住远程 decoder 的调用；
- 对超过 full-decode 上限的原图：`meta()` 可用；`thumbnail()` 走 `decodeScaled`
  （JPEG 用 DCT scaling，其他格式回退完整解码 + `thumbnail`）；
  `openPixels()` / `openOriginal()` / `encode()` 作用在原图上时抛 `ImageTooLargeException`。

### 4.3 内容寻址与缓存

```text
ImageId.hash = SHA-256(原始编码字节)
<dataDir>/images/<hash>.bin                   原图
<dataDir>/images/<hash>.meta                  probe 结果（CBOR）
<dataDir>/images/thumbs/<hash>/<edge>_<q>.<ext>  缩略图（按请求格式）
内存 decoded: LRU，key = hash，value = ImageData（按像素字节数限额）
```

- **原图**按内容寻址：同字节只存一份；`ingest` 先算 hash，命中则直接返回；
- `ImageId.format` 只是调用方的提示；真实格式以 probe 结果为准；
- **缩略图** key = `(hash, maxEdge, quality, format)`，落盘后可跨重启复用；
  `encode` 的 `format` / `quality` 不影响缩略图缓存；
- **解码结果**只在内存 LRU（默认 64 MiB），不落盘；冷启动按需重新解码；
- `evict` 删除原图、元数据与缩略图目录；后续 `meta` / `has` 返回 `null` / `false`。

> v1 的缩略图目录没有单独的字节额度淘汰；需要时可再加 LRU 或按目录限额清理。

### 4.4 原始像素与流式

- `openPixels()` 返回 `Flow<ByteArray>`：每块默认 256 KiB 的 RGBA8 字节，
  顺序为行优先、无填充；最后一块可能更小。
- `readPixels(offset, length)` 与 `openOriginal()` 复用同一套分块语义：
  适合按 Range 读取、按需分块；不注册成 HTTP URL。
- 两者底层都走 `@PublicApi` 的 `Flow<T>`（`SharedStreams` + `SHARED_STREAM_PULL/CLOSE`），
  不额外发明传输通道。
- 调用方取消 / 断开时，代理的 `finally` 发 `SHARED_STREAM_CLOSE`，服务侧取消 Flow。
- 如果需要给浏览器直出，由使用方自己把 `ImageResource` 包成 `Resource` 挂到 `/res/`；
  图片服务不负责 URL。

### 4.5 并发与 CPU

- `@PublicApi` 的 dispatch 在服务插件 Worker 上执行；**重活不能同步跑在 dispatcher 里**，
  否则会阻塞该插件的所有共享调用。
- `ingest` / `decode` / `encode` / `resize` / `thumbnail` 内部用
  `withContext(ctx.dispatchers.io)` 执行，并用信号量限制并发解码数（默认 2）；
- `ImageData` 不可变，可跨线程读；缓存表用 `Mutex` 保护，解码期间不持锁；
- `openPixels` 的 Flow 在 `ctx.scope` 上收集，按块 `emit`，不做整图复制。

### 4.6 生命周期与失败

| 场景 | 行为 |
| --- | --- |
| 业务插件停用 | 图片服务不受影响；它持有的代理随插件释放 |
| 图片服务停用 | Host 关闭该 owner 的全部句柄；使用方收到 `shared object closed` |
| 服务重新启用 | 使用方重新解析 `ctx.imageService`，用持久化的 `ImageKey` 调 `open` |
| 原图被 `evict` | `open(key)` 返回 null；派生代理仍可用到内存淘汰 |
| 解码失败 | `ImageException` → Host 错误回包 → 调用方拿到 `KeelRemoteException` |
| 尺寸超限 | 同上，错误信息带 `maxPixels` / `maxDimension` |

- 服务重启后，原图与缩略图仍在 `dataDir` / `cacheDir`，`ImageKey` 稳定，可重新打开；
- 派生图不持久化，重启后需要重新 `resize` / `thumbnail`；
- Host 的 `HostShared` / `HostSharedStreams` 负责句柄与流的清理，服务不自己维护跨插件表。

### 4.7 配置

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `image.maxInputBytes` | 64 MiB | `ingest` / `ingestFrom` 上限 |
| `image.maxPixels` | 32 MP | **full decode** 上限；大图走 `thumbnail` 的 `decodeScaled` |
| `image.maxDimension` | 16384 | 单边硬上限 |
| `image.decodedCacheBytes` | 64 MiB | 内存 LRU |
| `image.thumbnailCacheBytes` | 512 MiB | 缩略图磁盘额度；超出按最近访问淘汰，<= 0 不限 |
| `image.pixelsChunkBytes` | 256 KiB | `openPixels` / `readPixels` / `openOriginal` 的块大小 |
| `image.decodeConcurrency` | 2 | 同时解码数 |
| `image.maxThumbEdge` | 4096 | HTTP 缩略图允许的最大长边 |
| `image.defaultTimezoneOffsetMinutes` | null | EXIF 没写时区时的兜底偏移（分钟） |

配置通过 `ctx.config` 读取，缺省值落在 `plugin.json` / 配置模板里；
不在代码里散落常量。

### 4.8 观察

- `Log` tag `Image`：`ingest hash=… bytes=… format=…`、`decode ms=…`、
  `thumb hit=…`、`evict hash=…`；
- `stats()` 暴露命中率、缓存字节数，供控制台 / 指标插件读取；
- 不在热路径打印每块像素日志。

---

## 5. 典型流程

### 5.1 上传并生成头像

```kotlin
val id = ctx.imageService.ingest(bytes)             // 内容寻址、去重
val meta = ctx.imageService.meta(id)                // 持久化 id + meta
val avatar = ctx.imageService.thumbnail(            // 解码时直接缩到 256
    ImageThumbnailRequest(id, maxEdge = 256, format = "image/webp", quality = 90),
)
val png = ctx.imageService.encode(ImageEncodeRequest(id, "image/png"))  // 小字节，可直接落 storage
```

### 5.2 另一个插件复用

```kotlin
val meta = ctx.imageService.meta(id) ?: return      // id 来自持久化记录
val thumb = ctx.imageService.thumbnail(
    ImageThumbnailRequest(id, maxEdge = 128, format = "image/webp", quality = 80),
)
```

### 5.3 直接传 `Image` 代理（后续形态）

> v1 还没有 `Image` / `ImageResource` 代理；下面是需要“把图片对象直接传给另一个插件”时的目标形态。

可以。`@PublicApi` 支持共享对象作为参数，传的是 `SharedRef(handle)`，不传像素，也不需要 key：

```kotlin
// 插件 A
val image = ctx.imageService.ingest(bytes)
val result = ctx.processorService.process(image)   // 只传句柄

// 插件 B 的契约
@PublicApi
interface ProcessorService {
    suspend fun process(image: Image): Image
}
```

成立条件与边界：

- **B 的契约要认识 `Image` 类型**：`ProcessorService` 所在的 api 工件依赖
  `keel-plugin-image-api`，这样生成的分发器才能把 `SharedRef` 解码成 `Image` 代理；
  如果 B 完全不想依赖图片领域，就不该用这个签名，改用 `ByteArray` / `ImageId` /
  `ImageSource`。
- **没有 key 也能用**：key 的职责是持久化、跨重启和跨记录查找；A 手里已经有代理时，
  直接把句柄递给 B 就够了。
- **owner 仍是图片服务**：B 调 `image.encode(...)` / `image.openPixels()` 时，
  请求会经 Host 回到图片服务，不是 B 本地对象；A 停用不会影响这个代理。
  如果 `image` 是 A 自己 `keel-image` 新建并跨界的对象，则 owner 是 A，A 停用后
  B 的代理失效 —— 默认设计里图片都应由图片服务 own。
- **返回值决定新的 owner**：B 原样返回入参代理，owner 不变；B 新建 `Image` 返回，
  则 B 成为 owner，B 必须存活到使用方释放。
- **每次 `Image` 方法都是一跳 RPC**：A → B 一次，B → 图片服务一次；不是零成本本地调用，
  但避免了像素序列化。
- **超时**：链路已改为心跳 + RST（见 [public-api-design.md](public-api-design.md) §8.5），
  不设框架级总超时，业务时长由 `withTimeout` 决定。大图 `encode` / `resize` 走
  “提交任务 + 进度/结果 Flow”的异步模式。
- **没有逐对象 ACL**：拿到句柄就能调它的方法；把代理传给 B 等于授予 B 访问这张图的能力。

数量级上，A → B 传的是 16 字节左右的 `SharedRef`，不是 432MB 的像素；
这也是“代理 + 内容寻址”相对“传字节”的核心收益。

### 5.4 流式读取原始像素

```kotlin
val resource = image.resource()
val totalBytes = resource.size()
resource.open(offset = 0, length = 256L * 1024).collect { chunk ->
    // chunk 是 RGBA8 的一段连续字节
}
```

---

## 6. 构建、发布与许可

- `keel-image` 发布 klib（含各目标 `.a`）与 `THIRD-PARTY-NOTICES.md`；
  仓库内开发时 png / jpeg 工件从 `mavenLocal` 解析，首次需要执行一次
  `gradlew -p keel-thirdparty publishAll`；独立消费用 Maven 上的 klib；
- `keel-plugin-image` 发布 `.keel`，内含本插件 dylib 与 codec（codec 已静态并入 dylib）；
- `keel-plugin-image-api` 发布生成的 api klib；
- 消费方：
  ```kotlin
  commonMain.dependencies {
      api("moe.lolosia.keel:keel-plugin-image-api:<version>")
  }
  ```
  `plugin.json`：
  ```json
  { "id": "my-plugin", "requires": ["image"] }
  ```
- 图片服务自己的 manifest（`provides` 为空：它不是 capability）：
  ```json
  {
    "id": "image",
    "name": "Image Service",
    "entry": "keel_plugin_worker_main",
    "provides": [],
    "requires": [],
    "lib": { "mingwX64": "lib/mingwX64/keel_plugin_image.dll" }
  }
  ```
- 许可：zlib / libpng / libjpeg-turbo / libwebp / giflib 都是宽松许可，允许静态；
  不引入 libexif；`keel-image` 的 Maven 产物与 `.keel` 都要带许可与声明。

---

## 7. 验证计划

### `keel-image`

- 1x1 PNG、带 alpha 的 PNG、16-bit PNG；
- EXIF orientation 1–8 的 JPEG，确认输出像素已摆正；
- WebP 有损 / 无损；
- GIF 静态首帧，`animated` / `frameCount` 正确（静态 1，动画 0 = 未知）；
- 108MP（12000×9000）JPEG / PNG：`probe` 尺寸正确；
  `thumbnail(256)` 走 `decodeScaled`，内存峰值 < 32 MB；
  full `decode` 抛 `ImageTooLargeException`；
- 108MP 渐进式 JPEG：确认 scaled decode 的实际峰值；如果超过预算，
  单独加 `maxProgressivePixels` 或拒绝；
- 超限图片（像素数、单边、输入字节）抛 `ImageException`；
- encode → decode 往返的尺寸、alpha、格式正确。

### `keel-plugin-image`

- 同字节两次 `ingest` 只存一份；
- 缩略图落盘后重启服务仍可命中；
- 两个插件同时 `open(key)` 得到各自代理，互不影响；
- `openPixels` / `ImageResource` 分块顺序与总字节数正确；
- 调用方取消后服务侧 Flow 停止；
- 服务停用 → 使用方收到明确错误；重启后 `open(key)` 恢复；
- RK3566 上 2 个并发解码的内存峰值与耗时基线。

---

## 8. 分阶段实施

1. **P1 `keel-image` 骨架**：PNG / JPEG 解码、probe、尺寸限制、resize / thumbnail；
2. **P2 格式补齐**：WebP / GIF、PNG / JPEG / WebP 编码、EXIF 解析与方向；
3. **P3 `keel-plugin-image`**：契约、内容寻址存储、解码 LRU、缩略图、`Flow` 像素；
4. **P4 业务接入**：basic-biz 头像改用 `ctx.imageService`；可选 `/res/` 直出；
5. **P5 后续**：动画帧、ICC、更多格式、capability 形态（仅在确有共享 codec 需求时）。

> **P3 实现状态（2026-11-29）**
>
> - 新增 `keel-plugin-image`（`id = "image"`，`provides = []`）与 `keel-plugin-image-api`；
> - 契约用 MIME `String`，不依赖 `keel-image`，消费方不会把 codec 链进自己的 dylib；
> - `ImageService`：内容寻址 `ingest` / `ingestFrom`、`meta` / `has` / `evict` / `stats`、
>   `encode` / `thumbnail`、`openOriginal` / `openPixels` / `readPixels` 与 codec 注册表；
> - 内置四格式在服务进程内解码；第三方 codec 注册后按 MIME 分派，
>   输入 `ImageSource`、输出 RGBA8 `Flow<ByteArray>`；
> - SHA-256 内容地址、元数据 CBOR 侧车、解码 LRU、缩略图落盘、`/api/image` 入口；
> - `keel-plugin-ksp` 修复共享参数场景：提供者侧代理与分发器补上 `PublicApiDirectory`；
> - 已在 mingwX64 编译、链接、打包，并在 Host 里跑通 ingest → meta → pixels →
>   thumbnail → WebP 往返 → stats → evict；
> - 远程编码、`Image` / `ImageResource` 代理、缩略图额度淘汰留到后续。

> **P2.5 开放注册表（2026-11-29）**
>
> - `ImageFormat` 从 enum 改为 MIME `data class`，内置 PNG / JPEG / WebP / GIF 常量；
> - 新增 `ImageCodecProvider` / `ImageCodecs`：内置 codec 拆成四个 provider，
>   `ImageCodec` 退化为探测、上限校验、EXIF 方向与异常包装的门面；
> - 第三方可在启动阶段注册自定义 provider；`replace = true` 可替换内置实现；
> - 已在 `mingwX64` 冒烟：四格式与 EXIF 1–8 保持原行为，
>   自定义 provider 的注册 / 替换 / 注销、scaled 回退与异常包装均通过。

> **P2 实现状态（2026-11-29）**
>
> - WebP：解码走 `WebPDecodeRGBAInto`；编码走 `WebPEncodeRGBA`，
>   `quality = 100` 时改用 `WebPEncodeLosslessRGBA`；`VP8X` / `ANIM` / `ANMF`
>   能标记 `animated`，但动画 WebP 的首帧解码尚未接入 demux API；
> - GIF：首帧纯 Kotlin 解码（LZW / 透明色 / interlace / 背景色），
>   动画标记由块扫描得到，`frameCount = 0`；不编码；
> - 编码：PNG（libpng 简化写接口）、JPEG（TurboJPEG，白底合成、4:2:0）、
>   WebP；GIF 抛 `ImageException`；
> - EXIF：JPEG APP1 / PNG `eXIf` / WebP RIFF `EXIF` 的 Kotlin 最小解析，
>   支持 orientation 1–8、make / model / dateTime；解码后像素已摆正；
> - `ImageOps` 增加 `crop` / `rotate` / `flip`；
> - 已在 `mingwX64` 冒烟：四格式 probe/解码、PNG/JPEG/WebP 编码往返、
>   PNG `eXIf` orientation 1–8 像素级校验、JPEG APP1 与 WebP EXIF 方向、
>   静态 / 动画 GIF。

> **P1 实现状态（2026-11-29）**
>
> - 已实现：`probe` / `decode` / `decodeScaled`（JPEG 走 TurboJPEG DCT scaling）、
>   `ImageOps.resize` / `thumbnail`、`maxPixels` / `maxDimension` 上限；
> - PNG 全尺寸解码走 libpng 简化接口（`png_image`），调色板 / 16-bit / 灰度统一转 RGBA8；
>   `decodeScaled` 改走 `pngscale`（见 §10.2.3），不再受 `maxPixels` 限制；
> - encode / EXIF / WebP / GIF 未实现（P2）；
> - `THIRD-PARTY-NOTICES.md` / SBOM 已能由 `keelThirdpartyNotices` 生成，
>   但尚未作为 artifact 附到 klib 发布物；
> - 已在 `mingwX64` 冒烟（1x1 / alpha PNG、JPEG、4000×3000 大图 scaled decode、
>   超限拒绝、garbage 拒绝），三个目标均可编译。

---

## 9. 开放问题

1. 缓存粒度：是否把解码结果也落盘（当前推荐只在内存）。
2. 动画：GIF / WebP 的帧序列何时支持；是否返回 `Flow<ImageFrame>`。
3. ICC：是否引入色彩管理，还是明确只支持 sRGB。
4. 命名：`ingest` / `decode` / `store` 最终用哪个；`ImageResource` 是否保留。
5. 上限：32MP 是 full-decode 默认；RK3566 是否降到 16–24MP，需要实测内存与耗时；
   `decodeScaled` 的源尺寸上限是否要单独放宽。
6. 派生图 key 的规范：是否允许跨重启命中（当前不持久化）。
7. 可替换实现：第三方图片服务插件与默认实现同时存在时的加载顺序与 `provides` 约定。
8. 跨插件图片操作的超时：链路已改为心跳 + RST、业务 `withTimeout`，
   大图 `encode` / `resize` 走 Job + 进度 Flow，
   见 [public-api-design.md](public-api-design.md) §8.5。
9. 动画 WebP：当前只标记 `animated`，首帧解码需要 demux API（`WebPDemux` /
   `WebPDemuxGetFrame`）；GIF 已能解首帧，WebP 待补。
10. 第三方 codec 的分发形态：当前要求调用方在启动阶段显式 `register`；
    是否需要 `.keel` 插件形式的自动注册，或由 `keel-plugin-image` 统一收集。
11. `ImageFormat` 目前只有 MIME：是否需要扩展名、探测优先级等元数据；
    多个 provider 声明同一 MIME 时按注册顺序取第一个。
12. 远程 codec 的编码：契约里 `canEncode` 已预留，但 v1 只做内置编码；
    如果要让插件输出 AVIF 等格式，需要在不混用共享参数的前提下补请求对象。
13. `Image` / `ImageResource` 代理：当前用 `ImageId` + 服务方法替代；
    只有在“把图片对象直接传给另一个插件”成为真实需求时再引入每实例共享对象。
14. codec 生命周期：第三方插件停用后，服务里的代理会失效；是否需要在
    Host 层面通知图片服务自动注销，以及注销后已缓存解码结果的处理。
15. 缩略图磁盘额度：v1 没有按目录淘汰，长期运行需要补 LRU 或容量上限。

---

## 10. 下游需求与当前缺口核对（2026-11-29）

### 10.1 需求描述

下游业务大致需要这些能力：

- 图片上传后按内容去重、持久化，并能按 hash 反复取用；
- 任意尺寸缩略图，以及浏览器 / CDN 可直接消费的直出地址；
- 拍摄元数据（时间、设备、镜头、GPS）用于检索、时间线与地图散点；
- 大图、连拍原图不因解码上限被拒；
- 视频的时长、分辨率、封面与进度播放；
- 上传大文件时不整包进内存，最好能续传；
- 对外分享时的临时授权链接；
- 缓存命中率与容量统计。

### 10.2 图片服务已补齐（2026-11-29，我们做）

**交付**

- `mingwX64` / `linuxX64` / `linuxArm64` 三目标均能打包，`keelPackageRelease`
  生成含三份库的 `.keel`；
- 插件构建加 `maven-publish`，发布 `keel-plugin-image`（`.keel`）与
  `keel-plugin-image-api`；
- Linux `.so` 需要 PIC：`keel-thirdparty` 的 CMake 配置已对非 mingw 目标加
  `CMAKE_POSITION_INDEPENDENT_CODE=ON`，重建并重发 png / jpeg / webp 静态库后，
  两个 Linux 目标都能链接。

**元数据**

- `ExifInfo` / `ImageMeta` 已扩：`lens`、`aperture`、`exposureTime`、`iso`、
  `focalLengthMm`、`takenAtLocal`、`takenAtEpochMillis`、`takenAtOffsetMinutes`、
  `pixelWidth` / `pixelHeight`、`gpsLatitude` / `gpsLongitude` / `gpsAltitudeMeters`；
- 解析覆盖 IFD0 / EXIF IFD / GPS IFD，字段口径与后端 media 一致；
  新增 `image.defaultTimezoneOffsetMinutes` 作为 EXIF 缺时区时的兜底；
- 实测 JPEG（GPS 31.2417, 121.47 / 海拔 35m / +08:00）解析正确。

**HTTP 直出**

- `POST /api/image/ingest` 改用 `ctx.bodyBytes(...)`，>64 KiB 上传不再失败；
- 新增 `GET /api/image/{hash}/thumb?edge=&format=&quality=`；
- 原图与缩略图都带 `ETag` / `Cache-Control` / `If-None-Match` → 304；
  原图支持单段 `Range` → 206；
- 实测上传、meta、thumb、304、Range 均通过。

### 10.2.1 本轮补充（2026-11-29）

**缩略图语义**

- `ImageThumbnailRequest` 增加归一化 `crop` 与 `fit`（contain / cover）；
- 缩略图缓存 key 带 pipeline 指纹，裁剪 / cover 结果可跨重启复用；
- HTTP thumb 支持 `crop=x,y,w,h&fit=cover`；实测 64x64 cover 裁剪正确。

**缩放解码**

- WebP 走 `WebPDecoderConfig` 的 decoder scaling，不再整幅解码；
- GIF 在纯 Kotlin 解码时按目标尺寸采样，只分配目标画布；
- 实测 2000x1500 的 WebP / GIF 出 64x48 缩略图正常。

**流式**

- `openOriginal` 改为按块读文件，不再整包读入；
- `ingestFrom` 边收边写临时文件 + 增量 SHA-256，完成后原子 rename；
- HTTP ingest 仍用 `bodyBytes`（图片上限 64 MiB），跨插件 `ingestFrom` 已流式落盘。

### 10.2.2 缓存额度、远程编码与像素上限（2026-11-29）

**缩略图磁盘额度 / LRU**

- 新增 `image.thumbnailCacheBytes`（默认 512 MiB，`<= 0` 表示不限制）；
- 每写一张缩略图更新估算字节数，超过额度时按文件 mtime 从旧到新删到额度的 90%，
  并把删空的 hash 目录一起清掉；缩略图命中时 `utime` 刷新 mtime，淘汰按“最近访问”；
- `evict` 少掉一棵子树后把字节数标记为未知，下一次写入重新扫描。

**远程 codec 编码**

- `ImageCodec` 新增 `encode(pixels: ImageEncodeSource)`；
  `ImageEncodeSource : ImageSource` 同时携带 RGBA8 像素流与宽高 / 目标格式 / 质量，
  避免“共享对象参数 + 普通参数”混用（KSP 生成器不接受这种混用）；
- `ImageService.encode` / `thumbnail` 在目标 MIME 属于第三方且 `canEncode` 时走远程 codec，
  输出上限沿用 `maxInputBytes`；HTTP `thumb?format=` 的 `supportsEncode` 同步包含第三方。

**停用自动注销**

- 插件停用时 Host 回收它的共享句柄；图片服务在 `codecs()` 里逐个探活，
  并在远程 decode / encode 收到 “shared object closed” / “owner offline” 时自动摘除该 codec，
  后续请求按“no codec registered”处理；
- 插件仍可调用 `unregisterCodec` 显式注销，内置 codec 始终不可注销。

**像素 2 GiB**

- `decodeFull`（`decode` / `encode` / `openPixels` / `readPixels` 的共同入口）在解码前按
  `width * height * 4` 校验，超过 `Int.MAX_VALUE` 抛 `ImageTooLargeException`，
  不再让 `ByteArray` 长度溢出；
- 远程 codec 返回的流累计字节同样限制在 2 GiB 内；
- 真正支持 >2 GiB 像素需要分块解码或磁盘像素缓冲，明确不做（见 §10.3）。

### 10.2.3 PNG 抽样解码（2026-11-29）

`keel-thirdparty` 新增 `pngscale`：仓库自带 `keel_pngscale.c/.h`，用 libpng 低层行 API
解码，并在解码时按 `step = ceil(最长边 / maxEdge)` 做行 / 列抽样，输出 RGBA8。

- `setjmp` / `longjmp`、`png_struct`、行缓冲全部关在 C 内；K/N 只看到
  `keel_png_decode_scaled(...)` + `keel_png_free(...)`，返回错误码与错误字符串；
- 8/16-bit、调色板、tRNS、灰度、1/2/4-bit 统一展开成 8-bit RGBA；
- 非交错图逐行读取，只保留抽样命中的行，额外内存约为输出大小；
  交错图按 Adam7 pass 读入命中的行（约全图 `1/step`）再合并，最后做列抽样；
- `keel-image` 的 `PngCodec.decodeScaled` 改走它；40MP（8000×5000）PNG 出缩略图
  不再触发 `ImageTooLargeException`；
- 实测与 Python/PIL 的 `x=i*step, y=j*step` 精确采样逐像素一致（普通 RGB、
  Adam7 交错、16-bit 灰度、调色板 + tRNS、1-bit 五组）。

### 10.2.4 仍未做

- 无。本轮把上一版 §10.2.2 列出的三项都补齐或划定了明确边界。

### 10.3 明确不做（下游自行实现）

- **视频 / 音频**：时长、分辨率、封面帧、转码、播放进度都不进图片服务；
  需要时另做独立的媒体探测 / 转码能力。
- **签名直链**：`exp + sig` 的生成、校验、权限策略由下游路由或网关负责；
  图片服务只提供字节流。
- **分片 / 断点续传**：属于上传通道与 Host 请求体能力，不在图片服务内。
- **>2 GiB 的单幅 RGBA 像素**：`ImageData` 是单个 `ByteArray`，服务在解码前直接拒绝；
  需要分块解码 / 磁盘像素缓冲的形态不在当前实现内。
- **对象存储、CDN 边缘缓存、回源**：独立服务，图片服务只做内容寻址与编解码。
- **业务数据**：媒体索引、标签、评级、AI 打标、时间线 / 空间聚类、分享门户等，
  全部由下游维护。
- **统计报表**：图片服务只暴露 `stats()`；访问量、缓存命中趋势等聚合由下游自己算。
- **智能裁剪 / 水印排版**：主体识别、水印样式属于下游；
  图片服务最多提供基础裁剪与比例填充。
- **平台层**：ORM join / migration、日志指标接 SSE 不属于图片服务，另行推进。

---

## 11. 与现有文档的关系

- [public-api-design.md](public-api-design.md) §8.4：`Flow<T>` 的线协议与会话生命周期；
- [thirdparty-licensing.md](thirdparty-licensing.md)：codec 工件、静态链接与许可；
- [roadmap.md](roadmap.md)：`modules/codecs` 的迁移去向；
- [basic-stack-design.md](basic-stack-design.md)：为什么能力包不是默认形态；
- [classpath-design.md](classpath-design.md)：独立库与 Host 集成的分层先例。
