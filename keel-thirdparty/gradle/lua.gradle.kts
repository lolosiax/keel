import groovy.json.JsonSlurper
import org.gradle.api.GradleException
import org.gradle.api.Project
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

// Lua 5.4 的生成侧。
//
// 与 sqlite / bcrypt / zstd 共用 build/thirdparty/{src,tree,out} 布局：下载上游源码包 →
// 用 K/N 自带 clang + sysroot 把 src/*.c（排除 lua.c / luac.c）编成
// `out/<target>/liblua.a`，头文件汇总到 `out/include/lua/`，之后 stageAll 原样接手。
//
// 只出静态库：lua 由 keel-plugin-lua 能力包静态并进自己的动态库，
// 不要求每个插件都带一份 Lua 运行时，也不暴露 Lua 符号给插件。

/** manifest 里 `libraries.lua` 的描述。 */
data class LuaSpec(
    val name: String,
    val version: String,
    val url: String,
    val sha256: String,
) {
    val fileName: String get() = "$name-$version.tar.gz"

    /** 上游 tar.gz 解出来的顶层目录（`lua-5.4.7`）。 */
    val treeName: String get() = "$name-$version"
}

private class LuaTarget(
    val triple: String,
    val sysrootPrefix: String,
    /** mingw 的 sysroot 就是 msys2 目录本身；linux 在其子目录 sysroot/ 下。 */
    val sysrootInPrefix: String?,
)

private val luaTargets = mapOf(
    "mingwX64" to LuaTarget("x86_64-w64-mingw32", "msys2-mingw-w64-x86_64-", null),
    "linuxArm64" to LuaTarget("aarch64-linux-gnu", "aarch64-unknown-linux-gnu-gcc-", "aarch64-unknown-linux-gnu/sysroot"),
    "linuxX64" to LuaTarget("x86_64-linux-gnu", "x86_64-unknown-linux-gnu-gcc-", "x86_64-unknown-linux-gnu/sysroot"),
)

/** 解释器与编译器入口不编进库：它们各自有 main。 */
private val luaExcludedSources = setOf("lua.c", "luac.c")

private fun konanDependencies(): File {
    val root = System.getenv("KONAN_DATA_DIR")?.let(::File)
        ?: File(System.getProperty("user.home"), ".konan")
    return File(root, "dependencies")
}

private fun newest(candidates: List<File>): File? =
    candidates.maxWithOrNull { left, right -> compareVersions(versionOf(left.name), versionOf(right.name)) }

private fun compareVersions(left: List<Int>, right: List<Int>): Int {
    for (index in 0 until maxOf(left.size, right.size)) {
        val l = left.getOrElse(index) { 0 }
        val r = right.getOrElse(index) { 0 }
        if (l != r) return l.compareTo(r)
    }
    return 0
}

private fun versionOf(name: String): List<Int> =
    Regex("""\d+(?:\.\d+)*""").find(name)?.value
        ?.split('.')
        ?.mapNotNull { it.toIntOrNull() }
        .orEmpty()

private fun File.executable(name: String): File? =
    listOf(File(this, "bin/$name.exe"), File(this, "bin/$name")).firstOrNull { it.isFile }

private class LuaToolchain(val clang: File, val llvmAr: File, private val sysroots: Map<String, File>) {

    fun sysroot(target: String): File = sysroots[target]
        ?: throw GradleException(
            "缺少 $target 的 sysroot；请先执行一次 Kotlin/Native 构建以下载工具链，" +
                "或换一台支持该目标的机器"
        )
}

private fun detectLuaToolchain(): LuaToolchain {
    val dependencies = konanDependencies()
    if (!dependencies.isDirectory) {
        throw GradleException("找不到 Kotlin/Native 依赖目录：${dependencies.absolutePath}")
    }
    val dirs = dependencies.listFiles().orEmpty().filter { it.isDirectory }
    val llvm = newest(
        dirs.filter { it.name.startsWith("llvm-") && (it.name.contains("windows") || it.name.contains("linux")) }
    ) ?: throw GradleException("${dependencies.absolutePath} 里没有 llvm")
    val clang = llvm.executable("clang")
        ?: throw GradleException("${llvm.absolutePath}/bin 里找不到 clang")
    val llvmAr = llvm.executable("llvm-ar")
        ?: throw GradleException("${llvm.absolutePath}/bin 里找不到 llvm-ar")

    val sysroots = mutableMapOf<String, File>()
    luaTargets.forEach { (name, target) ->
        val prefix = newest(dirs.filter { it.name.startsWith(target.sysrootPrefix) })
            ?: return@forEach
        val sysroot = target.sysrootInPrefix?.let { File(prefix, it) } ?: prefix
        if (sysroot.isDirectory) sysroots[name] = sysroot
    }
    return LuaToolchain(clang, llvmAr, sysroots)
}

private class LuaBuild(private val project: Project) {

    fun register(manifestFile: File) {
        val spec = readSpec(manifestFile)
        val buildRoot = project.layout.buildDirectory.dir("thirdparty").get().asFile
        val sourcesDir = File(buildRoot, "src")
        val treeDir = File(buildRoot, "tree")
        val outDir = File(buildRoot, "out")
        val archiveName = "liblua.a"

        val download = project.tasks.register("downloadLuaSource") {
            group = "thirdparty"
            description = "下载 Lua 源码包（校验 sha256）"
            doLast {
                sourcesDir.mkdirs()
                val tarball = File(sourcesDir, spec.fileName)
                if (tarball.isFile && tarball.sha256() == spec.sha256.lowercase()) {
                    logger.info("已存在 ${spec.fileName}")
                    return@doLast
                }
                tarball.delete()
                logger.lifecycle("==> 下载 ${spec.fileName} <- ${spec.url}")
                fetch(spec.url, tarball)
                val actual = tarball.sha256()
                if (actual != spec.sha256.lowercase()) {
                    tarball.delete()
                    throw GradleException("sha256 不匹配（期望 ${spec.sha256}，实际 $actual）")
                }
            }
        }

        val extract = project.tasks.register("extractLuaSource") {
            group = "thirdparty"
            description = "把 Lua 源码包解到 build/thirdparty/tree"
            dependsOn(download)
            doLast {
                val tree = File(treeDir, spec.treeName)
                if (File(tree, "src/lua.h").isFile) return@doLast
                tree.mkdirs()
                logger.lifecycle("==> 解压 ${spec.fileName}")
                val process = ProcessBuilder(
                    "tar", "-xzf", File(sourcesDir, spec.fileName).path, "-C", treeDir.path
                ).redirectErrorStream(true).start()
                process.inputStream.use { it.copyTo(System.out) }
                val exit = process.waitFor()
                if (exit != 0) throw GradleException("解压失败（exit $exit）：${spec.fileName}")
            }
        }

        val compiled = luaTargets.keys.map { target ->
            project.tasks.register("compileLua${target.replaceFirstChar { it.uppercaseChar() }}") {
                group = "thirdparty"
                description = "交叉编译 Lua 静态库（$target）"
                dependsOn(extract)
                outputs.file(File(outDir, "$target/$archiveName"))
                doLast {
                    val toolchain = detectLuaToolchain()
                    val srcDir = File(File(treeDir, spec.treeName), "src")
                    val targetOut = File(outDir, target)
                    val objectDir = File(buildRoot, "cmake/$target/lua").also { it.mkdirs() }
                    targetOut.mkdirs()

                    val sources = srcDir.listFiles { file ->
                        file.isFile && file.extension == "c" && file.name !in luaExcludedSources
                    }.orEmpty().sortedBy { it.name }
                    if (sources.isEmpty()) throw GradleException("Lua 源码目录为空：${srcDir.absolutePath}")

                    val objects = sources.map { source ->
                        val obj = File(objectDir, source.name.removeSuffix(".c") + ".o")
                        run(
                            buildList {
                                add(toolchain.clang.path)
                                add("--target=${luaTargets.getValue(target).triple}")
                                add("--sysroot=${toolchain.sysroot(target).path}")
                                addAll(listOf("-O2", "-fPIC", "-std=gnu99", "-Wall"))
                                // Linux 下不把 Lua 符号带进能力包的导出表；mingw 会生成
                                // 大量 .drectve 警告，交给链接期默认行为
                                if (!target.startsWith("mingw")) add("-fvisibility=hidden")
                                add("-I${srcDir.path}")
                                addAll(listOf("-c", source.path, "-o", obj.path))
                            }
                        )
                        obj
                    }
                    val lib = File(targetOut, archiveName)
                    lib.delete()
                    run(listOf(toolchain.llvmAr.path, "rcs", lib.path) + objects.map { it.path })
                    logger.lifecycle("    -> $target/$archiveName (${lib.length() / 1024} KB)")
                }
            }
        }

        val headers = project.tasks.register("luaHeaders") {
            group = "thirdparty"
            description = "把 Lua 头文件汇总到 out/include/lua"
            dependsOn(extract)
            outputs.dir(File(outDir, "include/lua"))
            doLast {
                val srcDir = File(File(treeDir, spec.treeName), "src")
                val dest = File(outDir, "include/lua").also { it.mkdirs() }
                srcDir.listFiles { file -> file.isFile && file.extension == "h" }.orEmpty().forEach { from ->
                    Files.copy(from.toPath(), File(dest, from.name).toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }

        project.tasks.register("compileLuaAll") {
            group = "thirdparty"
            description = "编译 Lua 静态库并汇总头文件（三个目标）"
            dependsOn(compiled, headers)
        }
    }

    private fun readSpec(manifestFile: File): LuaSpec {
        @Suppress("UNCHECKED_CAST")
        val root = JsonSlurper().parse(manifestFile) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val libraries = root["libraries"] as? Map<String, Map<String, Any?>>
            ?: throw GradleException("${manifestFile.name} 缺少 libraries")
        val lua = libraries["lua"]
            ?: throw GradleException("${manifestFile.name}：libraries.lua 不存在")
        @Suppress("UNCHECKED_CAST")
        val source = lua["source"] as? Map<String, Any?>
            ?: throw GradleException("${manifestFile.name}：libraries.lua.source 不能为空")
        return LuaSpec(
            name = source["name"]?.toString().orEmpty(),
            version = lua["version"]?.toString().orEmpty(),
            url = source["url"]?.toString().orEmpty(),
            sha256 = source["sha256"]?.toString().orEmpty(),
        )
    }

    private fun fetch(url: String, target: File) {
        target.parentFile.mkdirs()
        if (url.startsWith("file:")) {
            Files.copy(File(URI(url)).toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return
        }
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 300_000
        connection.instanceFollowRedirects = true
        try {
            connection.inputStream.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun run(command: List<String>) {
        project.logger.lifecycle("==> ${command.joinToString(" ")}")
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (e: java.io.IOException) {
            throw GradleException("无法执行 ${command.first()}：${e.message}", e)
        }
        process.inputStream.use { it.copyTo(System.out) }
        val exit = process.waitFor()
        if (exit != 0) throw GradleException("编译失败（exit $exit）：${command.joinToString(" ")}")
    }

    private fun File.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

LuaBuild(project).register(file("manifest.json"))
