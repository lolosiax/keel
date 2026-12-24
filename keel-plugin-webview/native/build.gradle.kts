/*
 * 通用 WebView2 外壳 DLL 的构建入口：只负责调 CMake（VS / x64）。
 * 产物在 native/build/cmake/Release/，由插件工程的 copyNative 任务取走。
 */
import java.io.File

val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
val cmakeSource = layout.projectDirectory
val cmakeBuild = layout.buildDirectory.dir("cmake")
val releaseDir = cmakeBuild.map { it.dir("Release") }

/** 调 vswhere 查询本机 Visual Studio；查不到或失败返回 null。 */
fun queryVswhere(vararg args: String): String? = runCatching {
    val root = System.getenv("ProgramFiles(x86)") ?: "C:/Program Files (x86)"
    val exe = File(root, "Microsoft Visual Studio/Installer/vswhere.exe")
    if (!exe.isFile) return null
    val process = ProcessBuilder(listOf(exe.absolutePath) + args)
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
    process.waitFor()
    output.ifBlank { null }
}.getOrNull()

/** 按已安装的 VS 主版本选 CMake 生成器：默认 17（VS2022），装了 VS2026 用 18。 */
fun resolveGenerator(): String {
    (findProperty("keel.cmake.generator") as String?)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val version = queryVswhere("-latest", "-products", "*", "-property", "installationVersion") ?: return "Visual Studio 17 2022"
    return when {
        version.startsWith("18.") -> "Visual Studio 18 2026"
        version.startsWith("17.") -> "Visual Studio 17 2022"
        version.startsWith("16.") -> "Visual Studio 16 2019"
        else -> "Visual Studio 17 2022"
    }
}

/** 找 CMake 可执行文件：`-Pkeel.cmake=` > PATH > Visual Studio 内置 CMake。 */
fun resolveCmake(): String {
    (findProperty("keel.cmake") as String?)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val onPath = System.getenv("PATH").orEmpty()
        .split(File.pathSeparator)
        .map { File(it, if (isWindows) "cmake.exe" else "cmake") }
        .firstOrNull { it.isFile }
    if (onPath != null) return onPath.absolutePath
    return queryVswhere("-latest", "-products", "*", "-find", "**/cmake.exe")
        ?.lineSequence()
        ?.map { it.trim() }
        ?.firstOrNull { it.isNotEmpty() && File(it).isFile }
        ?: "cmake"
}

val cmakeExe = resolveCmake()
val cmakeGenerator = resolveGenerator()

val nativeConfigure by tasks.registering(Exec::class) {
    group = "native"
    description = "用 CMake 配置 WebView2 外壳工程（$cmakeGenerator / x64）"
    onlyIf { isWindows }
    inputs.property("cmakeExe", cmakeExe)
    inputs.property("cmakeGenerator", cmakeGenerator)
    inputs.file(cmakeSource.file("CMakeLists.txt"))
    outputs.file(cmakeBuild.map { it.file("CMakeCache.txt") })
    commandLine(
        cmakeExe,
        "-S", cmakeSource.asFile.absolutePath,
        "-B", cmakeBuild.get().asFile.absolutePath,
        "-G", cmakeGenerator,
        "-A", "x64",
    )
}

val nativeBuild by tasks.registering(Exec::class) {
    group = "native"
    description = "编译 WebView2 外壳 DLL（Release）"
    onlyIf { isWindows }
    dependsOn(nativeConfigure)
    inputs.dir(cmakeSource.dir("src"))
    inputs.dir(cmakeSource.dir("include"))
    outputs.dir(releaseDir)
    commandLine(
        cmakeExe,
        "--build", cmakeBuild.get().asFile.absolutePath,
        "--config", "Release",
    )
}
