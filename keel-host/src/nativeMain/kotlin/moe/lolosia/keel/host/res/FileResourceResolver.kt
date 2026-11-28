package moe.lolosia.keel.host.res

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import moe.lolosia.keel.api.res.Resource
import moe.lolosia.keel.api.res.ResourceResolver
import moe.lolosia.keel.host.plugin.fileSizeOrNull

/** 磁盘目录资源；`base` + `root` 是根，`name` 由 Host 保证不含 `..`。 */
internal class FileResourceResolver(
    base: String,
    root: String,
) : ResourceResolver {

    private val baseDir: String = base.trimEnd('/', '\\')
    private val rootDir: String = root.trim('/')

    override suspend fun resolve(name: String): Resource? = withContext(Dispatchers.IO) {
        // 文件系统路径不接受盘符段；合法 URL 名称里极少出现冒号
        if (name.split('/').any { it.contains(':') }) return@withContext null
        val path = listOf(baseDir, rootDir, name)
            .filter { it.isNotEmpty() }
            .joinToString("/")
        val size = fileSizeOrNull(path) ?: return@withContext null
        FileResource(
            name = name,
            path = path,
            size = size,
            lastModified = fileLastModifiedOrNull(path),
        )
    }
}
