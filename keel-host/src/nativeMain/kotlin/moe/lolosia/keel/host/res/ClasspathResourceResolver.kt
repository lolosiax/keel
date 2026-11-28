package moe.lolosia.keel.host.res

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import moe.lolosia.keel.api.res.ByteArrayResource
import moe.lolosia.keel.api.res.Resource
import moe.lolosia.keel.api.res.ResourceResolver
import moe.lolosia.keel.classpath.Classpath

/**
 * `.keel` 包内资源。
 *
 * 包内条目可能是 DEFLATED，无法按 offset 随机读；这里整条读入内存后交给
 * [ByteArrayResource]，因此 Range 与 ETag 都能正常工作。大媒体文件应使用
 * `file` / `storage` 来源，那条路径是真正分块读盘的。
 */
internal class ClasspathResourceResolver(
    private val classpath: Classpath,
    private val root: String,
) : ResourceResolver {

    override suspend fun resolve(name: String): Resource? = withContext(Dispatchers.IO) {
        val path = joinResourcePath(root, name)
        val bytes = classpath.read(path) ?: return@withContext null
        ByteArrayResource(
            name = name,
            bytes = bytes,
            lastModified = classpath.lastModified(path),
            // 包内条目通常没有独立 mtime：用内容哈希生成稳定 ETag，条件请求仍然可用
            etag = contentEtag(bytes),
        )
    }

    private fun contentEtag(bytes: ByteArray): String {
        var hash = -0x340d631b7bdddcdbL
        for (byte in bytes) {
            hash = (hash xor (byte.toLong() and 0xFF)) * 0x100000001b3L
        }
        return "\"${bytes.size}-${hash.toULong().toString(16)}\""
    }
}
