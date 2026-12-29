package moe.lolosia.keel.classpath

import java.io.File

/**
 * 磁盘目录实现（JVM 调试版）：直接读 [root] 下的文件。
 *
 * 与 Native 版语义一致：`entries` / `list` 不做目录遍历，只支持按路径 [read]。
 */
class DiskClasspath(private val root: String) : Classpath {

    override val entries: List<String> get() = list("")

    override fun read(path: String): ByteArray? {
        val rel = normalizeClasspathPath(path)
        if (rel.isEmpty() || hasParentSegment(rel)) return null
        val file = File(root.trimEnd('/'), rel)
        if (!file.isFile) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    /**
     * 开发模式需要目录遍历：`ctx.materialize("web")` 要把整个目录物化出来。
     *
     * Native 的 `.keel` 是 zip，天然支持列表；JVM 开发目录在这里补齐。
     */
    override fun list(prefix: String): List<String> {
        val base = File(root)
        if (!base.isDirectory) return emptyList()
        val p = normalizeClasspathPath(prefix)
        return base.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(base).invariantSeparatorsPath }
            .filter { p.isEmpty() || it.startsWith(p) }
            .sorted()
            .toList()
    }

    override val scheme: String = "file"

    override val origin: String get() = "$scheme://$root"
}
