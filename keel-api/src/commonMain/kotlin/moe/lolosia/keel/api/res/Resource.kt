package moe.lolosia.keel.api.res

import kotlinx.coroutines.flow.Flow

/**
 * 一个只读逻辑资源。
 *
 * 与 Spring 的 `Resource` 不同：这里没有 `File` / `URL` / `InputStream`，
 * 也不负责相对路径解析。元数据（[size] / [lastModified] / [etag]）必须能在
 * 不打开内容的情况下拿到，Host 才能做 `HEAD`、`If-None-Match` 与 `Content-Length`。
 *
 * [open] 每次都要返回全新的冷流，保证同一个资源可以被重复读取（Range 请求、
 * 重试、缓存校验都会多次打开）。流必须响应取消：客户端断开后 Host 会取消收集。
 */
interface Resource {

    /** 已归一化的逻辑名，相对挂载前缀；不含 `..`，统一 `/` 分隔。 */
    val name: String

    /** 字节数；未知返回 `null`。 */
    val size: Long?

    /** 最后修改时间（epoch 毫秒）；未知返回 `null`。 */
    val lastModified: Long?

    /** 媒体类型提示；`null` 时 Host 按扩展名推断。 */
    val contentType: String?

    /**
     * 完整的 ETag 头值（含引号，例如 `"abc"` / `W/"abc"`）。
     *
     * 为 `null` 时 Host 用 [size] + [lastModified] 生成弱 ETag；两者都未知时不发 ETag。
     */
    val etag: String?

    /** 能否按 offset / length 打开；`false` 时 Host 忽略 Range，整段返回。 */
    val seekable: Boolean get() = false

    /**
     * 打开内容流。
     *
     * @param offset 起始字节偏移；只在 [seekable] 为 true 时由 Host 传入
     * @param length 读取长度；`null` 表示读到结尾
     */
    fun open(offset: Long = 0, length: Long? = null): Flow<ByteArray>
}
