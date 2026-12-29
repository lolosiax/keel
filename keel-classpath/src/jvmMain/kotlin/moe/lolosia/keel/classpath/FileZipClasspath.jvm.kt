package moe.lolosia.keel.classpath

import java.io.File
import java.util.zip.ZipFile

/**
 * 读取磁盘上的 zip 文件（`.keel` 包）的 JVM 实现。
 *
 * 直接使用 `java.util.zip.ZipFile`，只读目标条目，不把整个包载入内存。
 *
 * @param filePath `.keel` 或普通 zip 的绝对路径
 * @param prefix 资源在 zip 内的前缀，例如 `.keel` 的 `resources/`
 */
class FileZipClasspath private constructor(
    private val zip: ZipFile,
    private val prefix: String,
    private val filePath: String,
) : Classpath {

    /** 逻辑路径（去掉 prefix）→ zip 条目名。 */
    private val byName: Map<String, String> = buildMap {
        val p = prefix
        for (entry in zip.entries()) {
            if (entry.isDirectory) continue
            val name = entry.name
            if (p.isEmpty()) {
                put(name, name)
            } else if (name.startsWith(p)) {
                put(name.removePrefix(p), name)
            }
        }
    }

    override val entries: List<String> get() = byName.keys.sorted()

    override fun read(path: String): ByteArray? {
        val name = byName[normalizeClasspathPath(path)] ?: return null
        val entry = zip.getEntry(name) ?: return null
        return runCatching { zip.getInputStream(entry).use { it.readBytes() } }.getOrNull()
    }

    override fun list(prefix: String): List<String> {
        val p = normalizeClasspathPath(prefix)
        return byName.keys.filter { p.isEmpty() || it.startsWith(p) }.sorted()
    }

    override fun exists(path: String): Boolean = byName.containsKey(normalizeClasspathPath(path))

    override fun lastModified(path: String): Long? {
        val name = byName[normalizeClasspathPath(path)] ?: return null
        val time = zip.getEntry(name)?.time ?: return null
        return if (time <= 0L) null else time
    }

    override val scheme: String = "keel"

    override val origin: String get() = "keel://$filePath"

    companion object {

        /**
         * 打开 zip 文件；[prefix] 为空表示 zip 根本身就是资源根。
         *
         * @throws IllegalArgumentException 文件不存在或不是有效 zip
         */
        fun open(filePath: String, prefix: String = ""): FileZipClasspath {
            require(File(filePath).isFile) { "zip 文件不存在：$filePath" }
            val zip = try {
                ZipFile(File(filePath))
            } catch (e: Throwable) {
                throw IllegalArgumentException("不是有效的 zip：$filePath", e)
            }
            val normalizedPrefix = normalizeClasspathPath(prefix).let {
                if (it.isEmpty() || it.endsWith("/")) it else "$it/"
            }
            return FileZipClasspath(zip, normalizedPrefix, filePath)
        }
    }
}
