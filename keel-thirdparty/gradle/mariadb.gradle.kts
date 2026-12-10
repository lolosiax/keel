import groovy.json.JsonSlurper
import org.gradle.api.GradleException
import org.gradle.api.Project
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

// MariaDB Connector/C 的生成侧。
//
// 与 sqlite.gradle.kts 共用 build/thirdparty/{src,tree,out} 布局，但 Connector/C 是
// CMake 工程：下载源码 → 工具链配置 → 构建 libmariadb 共享库。
//
// 产物布局（交给 stageAll 原样拆分）；头文件按目标分目录，因为 CMake 生成的
// `ma_config.h` / `config.h` 与目标相关：
//   out/<target>/libmariadb.*
//   out/<target>/include/mariadb/**（源码头 + 生成的 ma_config.h / mariadb_version.h）
//
// 工具链：
// - mingwX64（Windows 构建机）：K/N 的 msys2 gcc + sysroot + Schannel。
// - linuxX64 / linuxArm64：Linux 构建机直接用 konan 的 ct-ng gcc；Windows 构建机用
//   同一份 konan 的 LLVM clang + linux sysroot + lld 交叉（与 keel-abi 同一套）。
//   TLS 用 Ubuntu jammy 的固定版本 OpenSSL deb（见 opensslDeb）；Connector/C 的
//   `ma_crypt.h` 也依赖 SSL 后端，不能算 `WITH_SSL=OFF`。

/** manifest 里 `libraries.mariadb` 的描述。 */
data class MariadbSpec(
    val name: String,
    val version: String,
    val url: String,
    val sha256: String,
) {
    val fileName: String get() = "$name-$version.tar.gz"
    val treeName: String get() = "$name-$version"
}

private fun konanDependencies(): File {
    val root = System.getenv("KONAN_DATA_DIR")?.let(::File)
        ?: File(System.getProperty("user.home"), ".konan")
    return File(root, "dependencies")
}

private fun File.executable(name: String): File? =
    listOf(File(this, "bin/$name.exe"), File(this, "bin/$name")).firstOrNull { it.isFile }

/** CMake 写入 .cmake 文件时不会转义反斜杠；所有 -D 路径统一用正斜杠。 */
private fun File.cmakePath(): String = absolutePath.replace('\\', '/')

/**
 * 单个目标的工具链。
 *
 * [cmakeArgs] 是交叉编译要传给 CMake 的 `-DCMAKE_*`；[extraCArgs] 追加到 C 编译参数
 * （mingw 用强制的补丁头文件）。
 */
private class MariadbToolchain(
    val binDir: File,
    val compiler: File,
    val cmakeArgs: List<String>,
    val extraCArgs: List<String> = emptyList(),
)

/** 按前缀找 konan 下载的工具链目录；目录名带版本号，取最新的一个。 */
private fun konanDir(prefix: String): File {
    val dependencies = konanDependencies()
    if (!dependencies.isDirectory) {
        throw GradleException("找不到 Kotlin/Native 依赖目录：${dependencies.absolutePath}")
    }
    return dependencies.listFiles { file -> file.isDirectory && file.name.startsWith(prefix) }
        ?.maxByOrNull { it.name }
        ?: throw GradleException(
            "缺少 $prefix 工具链；请先让 Kotlin/Native 下载一次该目标的产物：${dependencies.absolutePath}"
        )
}

/** mingwX64：K/N 的 msys2 gcc + sysroot + Schannel 补丁头。 */
private fun mingwToolchain(project: Project): MariadbToolchain {
    val msys2 = konanDir("msys2-mingw-w64-x86_64-")
    fun tool(name: String): File = msys2.executable(name)
        ?: throw GradleException("${msys2.absolutePath}/bin 里找不到 $name")
    val llvm = konanDir("llvm-")
    val clang = llvm.executable("clang")
        ?: throw GradleException("${llvm.absolutePath}/bin 里找不到 clang")
    return MariadbToolchain(
        binDir = File(msys2, "bin"),
        compiler = clang,
        cmakeArgs = listOf(
            "-DCMAKE_SYSTEM_NAME=Windows",
            "-DCMAKE_SYSTEM_PROCESSOR=x86_64",
            "-DCMAKE_C_COMPILER=${clang.cmakePath()}",
            "-DCMAKE_C_COMPILER_TARGET=x86_64-w64-mingw32",
            "-DCMAKE_SYSROOT=${msys2.cmakePath()}",
            "-DCMAKE_RC_COMPILER=${tool("windres").cmakePath()}",
            "-DCMAKE_AR=${tool("ar").cmakePath()}",
            "-DCMAKE_RANLIB=${tool("ranlib").cmakePath()}",
            "-DCMAKE_TRY_COMPILE_TARGET_TYPE=STATIC_LIBRARY",
        ),
        extraCArgs = listOf("-include", project.file("mariadb/keel_schannel_compat.h").cmakePath()),
    )
}

/**
 * linuxX64 / linuxArm64。
 *
 * konan 里的 `*-linux-gnu-gcc` 是 Linux x86_64 可执行文件：Linux 构建机直接跑；
 * Windows 构建机改用同一份 konan 的 LLVM clang，带 `--target` 与 linux sysroot，
 * 由 lld 链接。
 */
private fun linuxToolchain(project: Project, target: String): MariadbToolchain {
    val triple = if (target == "linuxArm64") "aarch64-unknown-linux-gnu" else "x86_64-unknown-linux-gnu"
    val processor = if (target == "linuxArm64") "aarch64" else "x86_64"
    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    if (!isWindows) {
        val bin = File(konanDir("$triple-gcc-"), "bin")
        val compiler = File(bin, triple)
        check(compiler.isFile) { "找不到交叉 gcc：${compiler.absolutePath}" }
        return MariadbToolchain(
            binDir = bin,
            compiler = compiler,
            cmakeArgs = listOf(
                "-DCMAKE_SYSTEM_NAME=Linux",
                "-DCMAKE_SYSTEM_PROCESSOR=$processor",
                "-DCMAKE_C_COMPILER=${compiler.cmakePath()}",
                "-DCMAKE_TRY_COMPILE_TARGET_TYPE=STATIC_LIBRARY",
            ),
        )
    }
    val llvmBin = File(konanDir("llvm-"), "bin")
    val gccRoot = konanDir("$triple-gcc-")
    val sysroot = File(gccRoot, "$triple/sysroot")
    check(File(sysroot, "usr/include").isDirectory) { "缺少 linux sysroot：${sysroot.absolutePath}" }
    // clang 自己不带 crtbeginS.o / libgcc.a；把 konan 的 gcc 安装目录告诉它。
    val gccLib = File(gccRoot, "lib/gcc/$triple").listFiles()
        ?.filter { it.isDirectory }
        ?.maxByOrNull { it.name }
    val gccFlags = if (gccLib != null) " --gcc-toolchain=${gccRoot.cmakePath()} -B${gccLib.cmakePath()}" else ""
    val clang = File(llvmBin, "clang.exe")
    // K/N 的 LLVM 不带 llvm-ranlib；llvm-ar 以 `llvm-ranlib` 名字启动时就是 ranlib 模式。
    val ranlib = File(project.layout.buildDirectory.dir("thirdparty/tools").get().asFile, "llvm-ranlib.exe")
    if (!ranlib.isFile) {
        ranlib.parentFile.mkdirs()
        File(llvmBin, "llvm-ar.exe").copyTo(ranlib, overwrite = true)
    }
    return MariadbToolchain(
        binDir = llvmBin,
        compiler = clang,
        cmakeArgs = listOf(
            "-DCMAKE_SYSTEM_NAME=Linux",
            "-DCMAKE_SYSTEM_PROCESSOR=$processor",
            "-DCMAKE_C_COMPILER=${clang.cmakePath()}",
            "-DCMAKE_C_FLAGS=--target=$triple --sysroot=${sysroot.cmakePath()} -fPIC",
            "-DCMAKE_SHARED_LINKER_FLAGS=--target=$triple --sysroot=${sysroot.cmakePath()}$gccFlags -fuse-ld=lld -nostartfiles -Wl,-rpath,\$ORIGIN -lpthread -lm -ldl",
            "-DCMAKE_SKIP_BUILD_RPATH=ON",
            "-DCMAKE_AR=${File(llvmBin, "llvm-ar.exe").cmakePath()}",
            "-DCMAKE_RANLIB=${ranlib.cmakePath()}",
            "-DCMAKE_TRY_COMPILE_TARGET_TYPE=STATIC_LIBRARY",
        ),
    )
}

private fun toolchainFor(project: Project, target: String): MariadbToolchain = when (target) {
    "mingwX64" -> mingwToolchain(project)
    "linuxX64", "linuxArm64" -> linuxToolchain(project, target)
    else -> throw GradleException("MariaDB Connector/C 不支持目标：$target")
}

/**
 * Linux 目标链接期使用的 OpenSSL。
 *
 * Connector/C 的 TLS 与 `ma_crypt.h` 都硬依赖一个 SSL 后端，不支持 `WITH_SSL=OFF`；
 * 而 Windows 构建机没有 make，OpenSSL 又只有 make 构建。这里改用 Ubuntu jammy 的
 * 固定版本 deb（与 RK3566 的运行时一致），解出头文件与 `.so`，并把运行期库随
 * 能力包一起分发。后续要改为源码构建时，替换这段即可。
 */
private data class OpensslDeb(
    val devName: String,
    val devUrl: String,
    val devSha256: String,
    val runtimeName: String,
    val runtimeUrl: String,
    val runtimeSha256: String,
)

private fun opensslDeb(target: String): OpensslDeb = when (target) {
    "linuxArm64" -> OpensslDeb(
        devName = "libssl-dev_3.0.2-0ubuntu1.30_arm64.deb",
        devUrl = "http://ports.ubuntu.com/ubuntu-ports/pool/main/o/openssl/libssl-dev_3.0.2-0ubuntu1.30_arm64.deb",
        devSha256 = "8f8e53d5cbefd7ea0796cf43d1016b7c5d5ba31418eb5ef9bc5353374a60a04c",
        runtimeName = "libssl3_3.0.2-0ubuntu1.30_arm64.deb",
        runtimeUrl = "http://ports.ubuntu.com/ubuntu-ports/pool/main/o/openssl/libssl3_3.0.2-0ubuntu1.30_arm64.deb",
        runtimeSha256 = "1c4b8cc736eed8a0caafc385f854fa6852382221d84be4795f1d19a52b9fec53",
    )

    "linuxX64" -> OpensslDeb(
        devName = "libssl-dev_3.0.2-0ubuntu1.30_amd64.deb",
        devUrl = "http://archive.ubuntu.com/ubuntu/pool/main/o/openssl/libssl-dev_3.0.2-0ubuntu1.30_amd64.deb",
        devSha256 = "8a47dfa7f9bd4d54ac9dc9a1db14891a9133841bf44f12c3db086f2d4321bac6",
        runtimeName = "libssl3_3.0.2-0ubuntu1.30_amd64.deb",
        runtimeUrl = "http://archive.ubuntu.com/ubuntu/pool/main/o/openssl/libssl3_3.0.2-0ubuntu1.30_amd64.deb",
        runtimeSha256 = "d1b4636e32ac6d3b95d583ac05ac548b1aa248414bae1c51b14f54be0f8fd7bc",
    )

    else -> throw GradleException("OpenSSL 只用于 Linux 目标：$target")
}

/** 从属性 / 环境变量 / PATH / 常见安装位置找工具；找不到返回 null。 */
private fun findTool(
    project: Project,
    property: String,
    environment: String,
    name: String,
): File? {
    (project.findProperty(property) as String?)?.takeIf { it.isNotBlank() }?.let { return File(it) }
    System.getenv(environment)?.takeIf { it.isNotBlank() }?.let { return File(it) }

    val extra = mutableListOf<File>()
    System.getenv("APPDATA")?.let { appData ->
        File(appData, "Python").listFiles().orEmpty()
            .filter { it.isDirectory }
            .forEach { extra += File(it, "Scripts") }
    }
    extra += File("C:/Program Files/CMake/bin")

    val pathDirs = System.getenv("PATH").orEmpty()
        .split(File.pathSeparator)
        .filter { it.isNotBlank() }
        .map(::File)
    (pathDirs + extra).forEach { dir ->
        listOf(File(dir, "$name.exe"), File(dir, name)).firstOrNull { it.isFile }?.let { return it }
    }
    return null
}

private class MariadbBuild(private val project: Project) {

    private val isWindows = System.getProperty("os.name").lowercase().contains("win")

    fun register(manifestFile: File) {
        val spec = readSpec(manifestFile)
        val buildRoot = project.layout.buildDirectory.dir("thirdparty").get().asFile
        val sourcesDir = File(buildRoot, "src")
        val treeDir = File(buildRoot, "tree")
        val outDir = File(buildRoot, "out")

        /** 当前构建机能编的目标；mingw 只能在 Windows 构建机上编。 */
        val availableTargets = if (isWindows) {
            listOf("mingwX64", "linuxX64", "linuxArm64")
        } else {
            listOf("linuxX64", "linuxArm64")
        }

        val download = project.tasks.register("downloadMariadbSource") {
            group = "thirdparty"
            description = "下载 MariaDB Connector/C 源码包（校验 sha256）"
            outputs.file(File(sourcesDir, spec.fileName))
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

        val extract = project.tasks.register("extractMariadbSource") {
            group = "thirdparty"
            description = "把 Connector/C 源码包解到 build/thirdparty/tree"
            dependsOn(download)
            outputs.dir(File(treeDir, spec.treeName))
            doLast {
                val tree = File(treeDir, spec.treeName)
                if (File(tree, "CMakeLists.txt").isFile) return@doLast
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

        val compileTasks = availableTargets.map { target ->
            val cmakeBuildDir = File(buildRoot, "cmake/$target/mariadb")
            val targetOut = File(outDir, target)
            val includeOut = File(targetOut, "include/mariadb")

            project.tasks.register("compileMariadb$target") {
                group = "thirdparty"
                description = "编译 MariaDB Connector/C（$target）"
                dependsOn(extract)
                outputs.dir(targetOut)

                doLast {
                    val cmake = findTool(project, "keel.cmake", "CMAKE_COMMAND", "cmake")
                        ?: throw GradleException(
                            "找不到 cmake。请安装 CMake，或用 -Pkeel.cmake=<path> 指定；" +
                                "Python 用户可 python -m pip install cmake ninja"
                        )
                    val ninja = findTool(project, "keel.ninja", "NINJA", "ninja")
                        ?: throw GradleException(
                            "找不到 ninja。请安装 Ninja，或用 -Pkeel.ninja=<path> 指定；" +
                                "Python 用户可 python -m pip install ninja"
                        )

                    val toolchain = toolchainFor(project, target)
                    val tree = File(treeDir, spec.treeName)
                    cmakeBuildDir.deleteRecursively()
                    cmakeBuildDir.mkdirs()
                    targetOut.mkdirs()
                    includeOut.mkdirs()

                    val path = buildList {
                        add(toolchain.binDir)
                        add(toolchain.compiler.parentFile)
                        add(cmake.parentFile)
                        add(ninja.parentFile)
                        addAll(
                            System.getenv("PATH").orEmpty()
                                .split(File.pathSeparator)
                                .filter { it.isNotBlank() }
                                .map(::File)
                        )
                    }.joinToString(File.pathSeparator) { it.absolutePath }

                    val openssl = if (target == "mingwX64") null else ensureOpenssl(buildRoot, target, path)

                    val configure = buildList {
                        add(cmake.absolutePath)
                        add("-S"); add(tree.cmakePath())
                        add("-B"); add(cmakeBuildDir.cmakePath())
                        add("-G"); add("Ninja")
                        addAll(toolchain.cmakeArgs)
                        addAll(
                            listOf(
                                "-DCMAKE_BUILD_TYPE=Release",
                                "-DCMAKE_COMPILE_WARNING_AS_ERROR=OFF",
                                "-DBUILD_SHARED_LIBS=ON",
                                "-DWITH_UNIT_TESTS=OFF",
                                "-DWITH_CURL=OFF",
                                "-DWITH_EXTERNAL_ZLIB=OFF",
                                "-DWITH_DYNCOL=ON",
                            )
                        )
                        if (openssl == null) {
                            add("-DWITH_SSL=SCHANNEL")
                        } else {
                            add("-DWITH_SSL=OPENSSL")
                            add("-DOPENSSL_ROOT_DIR=${openssl.cmakePath()}")
                            add("-DOPENSSL_INCLUDE_DIR=${File(openssl, "include").cmakePath()}")
                            add("-DOPENSSL_SSL_LIBRARY=${File(openssl, "lib/libssl.so").cmakePath()}")
                            add("-DOPENSSL_CRYPTO_LIBRARY=${File(openssl, "lib/libcrypto.so").cmakePath()}")
                            // 交叉编译时 TRY_RUN 不能执行：LibreSSL 判定直接给 NO。
                            add("-DHAVE_LIBRESSL=0")
                            add("-DLIBRESSL_RESULT=0")
                        }
                        if (target == "mingwX64") {
                            // MinGW 有 nl_langinfo 符号但没有 langinfo.h；上游 WindowsCache 用空值，
                            // 这里显式定义成空，跳过 CHECK_FUNCTION_EXISTS 的误判。
                            add("-DHAVE_NL_LANGINFO=")
                        }
                        if (toolchain.extraCArgs.isNotEmpty()) {
                            // K/N 的 mingw sysroot 头文件较旧；补齐 Schannel 常量与 TLS 1.3 结构。
                            add("-DCMAKE_C_FLAGS=" + toolchain.extraCArgs.joinToString(" "))
                        }
                    }
                    run(configure, path, "cmake configure")

                    run(
                        listOf(
                            cmake.absolutePath,
                            "--build", cmakeBuildDir.cmakePath(),
                            "--target", "libmariadb",
                            "--parallel",
                        ),
                        path,
                        "cmake build",
                    )

                    if (target == "mingwX64") {
                        val dll = findNamed(cmakeBuildDir, "libmariadb.dll")
                            ?: throw GradleException("libmariadb.dll 未生成 [$target]")
                        // CMake 的 MinGW 导入库带 `lib` 前缀叠成 liblibmariadb.dll.a。
                        val importLib = findNamed(cmakeBuildDir, "liblibmariadb.dll.a")
                            ?: findNamed(cmakeBuildDir, "libmariadb.dll.a")
                            ?: throw GradleException("libmariadb.dll.a 未生成 [$target]")
                        copy(dll, File(targetOut, "libmariadb.dll"))
                        copy(importLib, File(targetOut, "libmariadb.dll.a"))
                    } else {
                        // SONAME 是 libmariadb.so.3；链接期用 libmariadb.so，运行期按 .so.3 解析。
                        val real = findNamed(cmakeBuildDir, "libmariadb.so.3")
                            ?: findNamed(cmakeBuildDir, "libmariadb.so")
                            ?: throw GradleException("libmariadb.so 未生成 [$target]")
                        copy(real, File(targetOut, "libmariadb.so"))
                        copy(real, File(targetOut, "libmariadb.so.3"))
                        // TLS 运行期库随能力包一起分发（libmariadb 的 DT_NEEDED）。
                        listOf("libssl.so.3", "libcrypto.so.3").forEach { name ->
                            copy(File(openssl!!, "lib/$name"), File(targetOut, name))
                        }
                    }

                    // 源码头 + CMake 生成头；都按 mariadb/ 前缀暴露，驱动侧 -I 指向该目录。
                    copyTree(File(tree, "include"), includeOut)
                    listOf("ma_config.h", "mariadb_version.h", "config.h").forEach { name ->
                        val generated = File(cmakeBuildDir, "include/$name")
                        if (generated.isFile) copy(generated, File(includeOut, name))
                    }
                    logger.lifecycle("    -> $target/libmariadb, include/mariadb")
                }
            }
        }

        project.tasks.register("compileMariadbAll") {
            group = "thirdparty"
            description = "编译 MariaDB Connector/C（$availableTargets）"
            dependsOn(compileTasks)
        }
    }

    /**
     * 解出 Linux 目标链接用的 OpenSSL：头文件 + `libssl.so` / `libcrypto.so`（链接名）+ 运行期 `.so.3`。
     *
     * 结果缓存在 `build/thirdparty/openssl/<target>`，重复构建不会重新下载。
     */
    private fun ensureOpenssl(buildRoot: File, target: String, path: String): File {
        val dir = File(buildRoot, "openssl/$target")
        val include = File(dir, "include/openssl")
        val lib = File(dir, "lib")
        if (File(include, "ssl.h").isFile &&
            File(include, "opensslconf.h").isFile &&
            File(lib, "libssl.so.3").isFile &&
            File(lib, "libcrypto.so.3").isFile
        ) {
            return dir
        }

        val spec = opensslDeb(target)
        val src = File(buildRoot, "src/openssl")
        val devDeb = File(src, spec.devName)
        val runtimeDeb = File(src, spec.runtimeName)
        fetchVerified(spec.devUrl, devDeb, spec.devSha256)
        fetchVerified(spec.runtimeUrl, runtimeDeb, spec.runtimeSha256)

        val devTree = File(buildRoot, "openssl/.extract/$target-dev")
        extractDeb(devDeb, devTree, path)
        copyTree(File(devTree, "usr/include/openssl"), include)
        // 架构相关的 opensslconf.h / configuration.h 在 usr/include/<triple>/openssl，
        // 主目录里的同名条目是符号链接，单独拷贝会断链，合并进来补全。
        File(devTree, "usr/include").listFiles().orEmpty()
            .firstOrNull { it.isDirectory && it.name.endsWith("-linux-gnu") }
            ?.let { File(it, "openssl") }
            ?.takeIf { it.isDirectory }
            ?.let { copyTree(it, include) }

        val runtimeTree = File(buildRoot, "openssl/.extract/$target-runtime")
        extractDeb(runtimeDeb, runtimeTree, path)
        val libDir = File(runtimeTree, "usr/lib").listFiles()
            ?.firstOrNull { it.isDirectory && it.name.endsWith("-linux-gnu") }
            ?: throw GradleException("libssl3 里找不到 usr/lib/<triple>/：${runtimeTree.absolutePath}")
        listOf("libssl.so.3", "libcrypto.so.3").forEach { name ->
            val real = File(libDir, name)
            copy(real, File(lib, name))
            // 链接期用不带版本号的库名（-lssl / -lcrypto）。
            copy(real, File(lib, name.removeSuffix(".3")))
        }

        devTree.deleteRecursively()
        runtimeTree.deleteRecursively()
        logger.lifecycle("    -> openssl/$target（头文件 + libssl/libcrypto）")
        return dir
    }

    private fun fetchVerified(url: String, target: File, sha256: String) {
        target.parentFile.mkdirs()
        if (target.isFile && target.sha256() == sha256.lowercase()) return
        target.delete()
        logger.lifecycle("==> 下载 ${target.name}")
        fetch(url, target)
        val actual = target.sha256()
        if (actual != sha256.lowercase()) {
            target.delete()
            throw GradleException("sha256 不匹配（${target.name}：期望 $sha256，实际 $actual）")
        }
    }

    /** deb 是 ar 归档；Windows 的 bsdtar 能直接解开，Linux 用 binutils 的 `ar`。 */
    private fun extractDeb(deb: File, dest: File, path: String) {
        dest.deleteRecursively()
        dest.mkdirs()
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        tmp.deleteRecursively()
        tmp.mkdirs()
        try {
            if (isWindows) {
                run(listOf("tar", "-xf", deb.absolutePath, "-C", tmp.absolutePath), path, "解开 ${deb.name}")
            } else {
                run(listOf("ar", "x", deb.absolutePath), path, "解开 ${deb.name}", tmp)
            }
            val data = tmp.listFiles().orEmpty().firstOrNull { it.name.startsWith("data.tar") }
                ?: throw GradleException("${deb.name} 里没有 data.tar")
            // 普通 Windows 权限下 bsdtar 建不了符号链接（deb 里 usr/lib/*/libssl.so、
            // usr/include/openssl/opensslconf.h 等是链接），但真实文件仍会解出；
            // 后续 ensureOpenssl 拷贝缺文件时会明确报错，这里不让链接失败中断整个解包。
            run(
                listOf("tar", "-xf", data.absolutePath, "-C", dest.absolutePath),
                path,
                "解开 ${data.name}",
                tolerateSymlinkFailure = isWindows,
            )
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun readSpec(manifestFile: File): MariadbSpec {
        @Suppress("UNCHECKED_CAST")
        val root = JsonSlurper().parse(manifestFile) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val libraries = root["libraries"] as? Map<String, Map<String, Any?>>
            ?: throw GradleException("${manifestFile.name} 缺少 libraries")
        val mariadb = libraries["mariadb"]
            ?: throw GradleException("${manifestFile.name}：libraries.mariadb 不存在")
        @Suppress("UNCHECKED_CAST")
        val source = mariadb["source"] as? Map<String, Any?>
            ?: throw GradleException("${manifestFile.name}：libraries.mariadb.source 不能为空")
        return MariadbSpec(
            name = source["name"]?.toString().orEmpty(),
            version = mariadb["version"]?.toString().orEmpty(),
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

    private fun copyTree(from: File, to: File) {
        if (!from.isDirectory) throw GradleException("缺少头文件目录：${from.absolutePath}")
        from.walkTopDown().filter { it.isFile }.forEach { file ->
            val relative = from.toPath().relativize(file.toPath()).toString().replace('\\', '/')
            copy(file, File(to, relative))
        }
    }

    private fun copy(from: File, to: File) {
        if (!from.isFile) throw GradleException("缺少文件：${from.absolutePath}")
        to.parentFile?.mkdirs()
        Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun findNamed(root: File, name: String): File? =
        root.walkTopDown().firstOrNull { it.isFile && it.name == name }

    private fun run(
        command: List<String>,
        path: String,
        label: String,
        workDir: File? = null,
        tolerateSymlinkFailure: Boolean = false,
    ) {
        project.logger.lifecycle("==> $label: ${command.joinToString(" ")}")
        val process = try {
            ProcessBuilder(command)
                .apply {
                    environment()["PATH"] = path
                    if (workDir != null) directory(workDir)
                }
                .redirectErrorStream(true)
                .start()
        } catch (e: java.io.IOException) {
            throw GradleException("无法执行 ${command.first()}：${e.message}", e)
        }
        process.inputStream.use { it.copyTo(System.out) }
        val exit = process.waitFor()
        if (exit != 0) {
            if (tolerateSymlinkFailure) {
                project.logger.warn(
                    "!!  $label 有部分条目未能解出（通常是符号链接）；" +
                        "继续解包，缺失文件会在后续拷贝时明确报错"
                )
            } else {
                throw GradleException("$label 失败（exit $exit）")
            }
        }
    }

    /** 下载校验用的 sha256。 */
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

MariadbBuild(project).register(file("manifest.json"))
