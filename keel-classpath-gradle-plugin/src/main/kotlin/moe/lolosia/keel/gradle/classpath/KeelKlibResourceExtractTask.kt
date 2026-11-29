package moe.lolosia.keel.gradle.classpath

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.util.zip.ZipFile

/**
 * 把依赖 klib / jar 里 `default/resources/` 下的资源解到暂存目录。
 *
 * klib 是 zip；`moe.lolosia.keel.klib` 把资源写在 `default/resources/`。
 * 末端二进制（应用了 `moe.lolosia.keel.classpath` 的工程）在打包 `classpath.zip`
 * 前先跑这个任务，把整个依赖链（含传递依赖）里的资源合并进来，避免 klib 里的
 * 代码运行期读不到随库发布的资源。
 *
 * 合并语义与 classpath.zip 一致：同路径先入者优先，输入按路径排序保证可复现。
 */
abstract class KeelKlibResourceExtractTask : DefaultTask() {

    /** 依赖 klib / jar；通常是 `<target>CompileKlibraries` 配置。 */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val archives: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    /** klib 内资源前缀，去掉前缀后的相对路径写入暂存目录。 */
    @get:Input
    var resourcePrefix: String = "default/resources/"

    @TaskAction
    fun extract() {
        val output = outputDirectory.get().asFile
        output.deleteRecursively()
        output.mkdirs()

        val prefix = resourcePrefix.trimStart('/')
        val root = output.canonicalFile.toPath()
        val seen = HashSet<String>()

        archives.files
            .asSequence()
            .filter { it.isFile && (it.name.endsWith(".klib") || it.name.endsWith(".jar")) }
            .sortedBy { it.absolutePath }
            .forEach { archive ->
                runCatching { extractArchive(archive, prefix, output, root, seen) }
                    .onFailure { logger.warn("keel: 读取 ${archive.name} 的 klib 资源失败：${it.message}") }
            }
    }

    private fun extractArchive(
        archive: File,
        prefix: String,
        output: File,
        root: java.nio.file.Path,
        seen: MutableSet<String>,
    ) {
        ZipFile(archive).use { zip ->
            for (entry in zip.entries()) {
                if (entry.isDirectory) continue
                val name = entry.name
                if (!name.startsWith(prefix)) continue
                val relative = name.removePrefix(prefix)
                if (relative.isEmpty()) continue

                // 资源名来自依赖包，按不可信输入处理：拒绝跳出暂存目录的路径
                val target = File(output, relative).canonicalFile
                if (!target.toPath().startsWith(root)) continue
                if (!seen.add(relative)) continue

                target.parentFile.mkdirs()
                zip.getInputStream(entry).use { input ->
                    target.outputStream().use { outputStream -> input.copyTo(outputStream) }
                }
            }
        }
    }
}
