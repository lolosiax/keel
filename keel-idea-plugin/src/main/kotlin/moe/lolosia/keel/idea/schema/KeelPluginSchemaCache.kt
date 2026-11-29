package moe.lolosia.keel.idea.schema

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.OrderEnumerator
import com.intellij.openapi.roots.OrderRootType
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.roots.libraries.Library
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.util.Processor
import java.io.File
import java.util.zip.ZipFile

/**
 * 从工程实际解析到的 keel-api 产物里读取 `plugin.json` 的 JSON Schema。
 *
 * schema 随 klib / metadata jar 发布在 `default/resources/keel/plugin.schema.json`，
 * 因此这里优先读依赖里的版本，只有找不到时才回落到插件自带的副本。这样 keel-api
 * 升级（插件协议变化）后，开发者即使没升级 IDEA 插件也能拿到匹配的 schema。
 *
 * 查找顺序：
 * 1. 工程库依赖（`OrderRootType.CLASSES`）：klib / jar 本体，或包含 klib 的目录；
 * 2. `keel-api` 工程模块的构建产物（composite / 同仓开发时不会出现在库依赖里）。
 */
class KeelPluginSchemaCache(private val project: Project) {

    private val cachedSchema: CachedValue<SchemaCandidate?> = create(::locate)

    private val cachedFile: CachedValue<VirtualFile?> =
        create { cachedSchema.value?.let(::materialize) }

    private fun <T> create(compute: () -> T): CachedValue<T> =
        CachedValuesManager.getManager(project).createCachedValue(
            CachedValueProvider {
                CachedValueProvider.Result.create(
                    compute(),
                    ProjectRootModificationTracker.getInstance(project),
                )
            },
            false,
        )

    /** 取出 schema 并落到临时文件；同一版本只写一次。 */
    fun schemaFile(): VirtualFile? {
        // 索引未就绪时先不落缓存：此时库根可能还拿不到，返回 null 让调用方用兜底副本，
        // 索引完成后的下一次查询会重新解析。
        if (DumbService.isDumb(project)) return null
        return cachedFile.value
    }

    private fun locate(): SchemaCandidate? {
        var best: SchemaCandidate? = null
        for (root in collectRoots()) {
            val candidate = readCandidate(root) ?: continue
            if (best == null || compareVersions(candidate.version, best.version) > 0) {
                best = candidate
            }
        }
        if (best != null) {
            val version = best.version.ifBlank { "?" }
            LOG.info("plugin.json schema: ${best.origin} (version=$version)")
        }
        return best
    }

    private fun collectRoots(): List<VirtualFile> {
        val roots = LinkedHashSet<VirtualFile>()
        ApplicationManager.getApplication().runReadAction {
            ignoreFailures {
                OrderEnumerator.orderEntries(project).librariesOnly()
                    .forEachLibrary(
                        Processor { library: Library ->
                            library.getFiles(OrderRootType.CLASSES).forEach { roots.add(it) }
                            true
                        },
                    )
            }
            ignoreFailures { collectModuleRoots(roots) }
        }
        return roots.toList()
    }

    /**
     * composite build 下 keel-api 是工程依赖，不进库依赖；直接看它的构建产物。
     * 只扫 `build/libs` 与 `build/classes/kotlin/<target>/main/klib`，范围有限。
     */
    private fun collectModuleRoots(roots: MutableSet<VirtualFile>) {
        for (module in ModuleManager.getInstance(project).modules) {
            if (!module.name.contains(KEEL_API, ignoreCase = true)) continue
            for (content in ModuleRootManager.getInstance(module).contentRoots) {
                val build = content.findChild("build") ?: continue
                build.findChild("libs")?.children?.forEach { roots.add(it) }
                val classes = build.findFileByRelativePath("classes/kotlin") ?: continue
                for (target in classes.children.orEmpty()) {
                    val klibs = target.findFileByRelativePath("main/klib") ?: continue
                    for (klib in klibs.children.orEmpty()) {
                        if (klib.findFileByRelativePath(SCHEMA_ENTRY) != null) roots.add(klib)
                    }
                }
            }
        }
    }

    private fun readCandidate(root: VirtualFile): SchemaCandidate? {
        if (!root.isInLocalFileSystem) return null
        if (root.isDirectory) {
            val direct = root.findFileByRelativePath(SCHEMA_ENTRY)
            if (direct != null && !direct.isDirectory) {
                val text = readText(direct) ?: return null
                return SchemaCandidate(versionOf(root.path), root.path, text)
            }
            for (child in root.children.orEmpty()) {
                if (!isKeelApiArtifact(child.name)) continue
                readCandidate(child)?.let { return it }
            }
            return null
        }
        if (!isKeelApiArtifact(root.name)) return null
        val text = readArchive(File(root.path)) ?: return null
        return SchemaCandidate(versionOf(root.name), root.path, text)
    }

    private fun readArchive(file: File): String? = ignoreFailures {
        val zip = ZipFile(file)
        try {
            val entry = zip.getEntry(SCHEMA_ENTRY) ?: return@ignoreFailures null
            if (entry.size > MAX_SCHEMA_BYTES) return@ignoreFailures null
            zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            zip.close()
        }
    }

    private fun readText(file: VirtualFile): String? = ignoreFailures {
        if (file.length > MAX_SCHEMA_BYTES) return@ignoreFailures null
        file.contentsToByteArray().toString(Charsets.UTF_8)
    }

    private fun materialize(candidate: SchemaCandidate): VirtualFile? = ignoreFailures {
        val dir = File(PathManager.getTempPath(), "keel-schema")
        dir.mkdirs()
        val version = candidate.version.ifBlank { "local" }
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val file = File(dir, "plugin-$version.json")
        val bytes = candidate.text.toByteArray(Charsets.UTF_8)
        if (!file.isFile || !file.readBytes().contentEquals(bytes)) {
            file.writeBytes(bytes)
        }
        LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)
    }

    private inline fun <T> ignoreFailures(block: () -> T): T? =
        try {
            block()
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private fun isKeelApiArtifact(name: String): Boolean =
        name.startsWith("$KEEL_API-", ignoreCase = true) &&
            (name.endsWith(".klib") || name.endsWith(".jar"))

    private fun versionOf(path: String): String =
        VERSION_PATTERN.find(path.substringAfterLast('/').substringAfterLast('\\'))
            ?.groupValues?.get(1)
            .orEmpty()

    /** 只比较 klib / jar 文件名里的版本；数字段按数值比较，其它段按字符串。 */
    private fun compareVersions(a: String, b: String): Int {
        val left = if (a.isBlank()) "0" else a
        val right = if (b.isBlank()) "0" else b
        val leftParts = left.split('.', '-', '_', '+')
        val rightParts = right.split('.', '-', '_', '+')
        for (i in 0 until maxOf(leftParts.size, rightParts.size)) {
            val x = leftParts.getOrNull(i).orEmpty()
            val y = rightParts.getOrNull(i).orEmpty()
            val nx = x.toIntOrNull()
            val ny = y.toIntOrNull()
            val cmp = if (nx != null && ny != null) nx.compareTo(ny) else x.compareTo(y)
            if (cmp != 0) return cmp
        }
        return 0
    }

    private class SchemaCandidate(val version: String, val origin: String, val text: String)

    companion object {
        private val LOG: Logger = Logger.getInstance(KeelPluginSchemaCache::class.java)

        private const val KEEL_API = "keel-api"
        private const val SCHEMA_ENTRY = "default/resources/keel/plugin.schema.json"
        private const val MAX_SCHEMA_BYTES = 1024 * 1024

        private val VERSION_PATTERN = Regex("-(\\d[^/\\\\]*)\\.(?:klib|jar)$")

        fun getInstance(project: Project): KeelPluginSchemaCache =
            project.getService(KeelPluginSchemaCache::class.java)
    }
}
