/*
 * 通用 WebView2 外壳 DLL 的构建入口：只负责调 CMake（VS2022 / x64）。
 * 产物在 native/build/cmake/Release/，由插件工程的 copyNative 任务取走。
 */
val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
val cmakeSource = layout.projectDirectory
val cmakeBuild = layout.buildDirectory.dir("cmake")
val releaseDir = cmakeBuild.map { it.dir("Release") }

val nativeConfigure by tasks.registering(Exec::class) {
    group = "native"
    description = "用 CMake 配置 WebView2 外壳工程（VS2022 / x64）"
    onlyIf { isWindows }
    inputs.file(cmakeSource.file("CMakeLists.txt"))
    outputs.file(cmakeBuild.map { it.file("CMakeCache.txt") })
    commandLine(
        "cmake",
        "-S", cmakeSource.asFile.absolutePath,
        "-B", cmakeBuild.get().asFile.absolutePath,
        "-G", "Visual Studio 17 2022",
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
        "cmake",
        "--build", cmakeBuild.get().asFile.absolutePath,
        "--config", "Release",
    )
}
