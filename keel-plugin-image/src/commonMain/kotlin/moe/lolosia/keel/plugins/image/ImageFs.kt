package moe.lolosia.keel.plugins.image

/**
 * 图片服务的最小文件工具。
 *
 * 只覆盖内容寻址需要的动作；不引通用 IO 抽象，也不碰 Host 的工作目录。
 * Native 用 POSIX `FILE*` / `dirent`，JVM 调试回路用 `java.nio.file`。
 */
internal expect object ImageFs {

    fun exists(path: String): Boolean

    fun readBytes(path: String): ByteArray?

    fun writeBytes(path: String, bytes: ByteArray)

    /** 追加写入；用于流式 ingest 边收边落盘。 */
    fun appendBytes(path: String, bytes: ByteArray)

    fun move(from: String, to: String): Boolean

    /** 先写临时文件再替换，避免读到半个文件。 */
    fun writeAtomic(path: String, bytes: ByteArray)

    fun delete(path: String): Boolean

    fun deleteTree(path: String)

    fun fileSize(path: String): Long

    /** 把访问时间 / 修改时间刷新到现在；缩略图 LRU 用它记录命中。 */
    fun touch(path: String): Boolean

    /** 读取 `[offset, offset + length)`；越界或文件不存在返回 null。 */
    fun readRange(path: String, offset: Long, length: Long): ByteArray?

    fun listNames(dir: String): List<String>?

    fun mkdirs(path: String)

    /** 最后修改时间（毫秒）；文件不存在返回 0。 */
    fun modifiedMillis(path: String): Long
}
