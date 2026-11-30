import groovy.json.JsonSlurper
import java.io.File
import java.security.MessageDigest
import org.gradle.api.publish.maven.MavenPublication

/**
 * Lua 5.4 脚本能力包：纯 C 动态库 + `plugin.json` 打成 `.keel`。
 *
 * 与 `keel-database-sqlite` 的结构一致：从 `keel-thirdparty` 消费
 * `lua-<target>` 的 `include/` + `liblua.a`，静态并进能力包，
 * 部署时 `lib/<target>/` 只有一个入口库。
 *
 * 两个 Lua 预置脚本（json / prelude）在构建期生成 C 头文件，
 * 运行时随 state 初始化注入，不依赖真实文件系统。
 */
plugins {
    base
    `maven-publish`
}

group = "moe.lolosia.keel"
version = libs.versions.keel.get()

apply(from = "../gradle/publishing.gradle.kts")

val cppDir = layout.projectDirectory.dir("src/nativeCpp")
val luaDir = layout.projectDirectory.dir("src/lua")
val keelAbiDir = layout.projectDirectory.dir("../keel-abi/src/nativeCpp")
val outputRoot = layout.buildDirectory.dir("keel")
val generatedDir = layout.buildDirectory.dir("generated/prelude")

// Lua 的坐标来自 keel-thirdparty 的 manifest：版本 + revision → `<version>-keel.<revision>`
val thirdpartyManifest = JsonSlurper()
    .parse(layout.projectDirectory.file("../keel-thirdparty/manifest.json").asFile) as Map<*, *>
@Suppress("UNCHECKED_CAST")
val luaSpec = (thirdpartyManifest["libraries"] as Map<String, Map<String, Any?>>).getValue("lua")
val luaVersion = luaSpec["version"].toString()
val luaRevision = (luaSpec["revision"] as Number).toInt()
val thirdpartyVersion = "$luaVersion-keel.$luaRevision"

/** K/N 下载的交叉工具链目录；目录名带版本号，按前缀找。 */
fun konanDependencies(): File {
    val root = System.getenv("KONAN_DATA_DIR")?.let(::File)
        ?: File(System.getProperty("user.home"), ".konan")
    return File(root, "dependencies")
}

private class CToolchain(val binDir: File, val gcc: String)

private fun findToolchainDir(prefix: String): File {
    val deps = konanDependencies()
    return deps.listFiles { file -> file.isDirectory && file.name.startsWith(prefix) }
        ?.maxByOrNull { it.name }
        ?: error("未找到 $prefix 工具链，请先让 Kotlin/Native 下载一次该目标的产物：${deps.absolutePath}")
}

private fun toolchainFor(target: String): CToolchain = when (target) {
    "mingwX64" -> {
        val dir = File(findToolchainDir("msys2-mingw-w64-x86_64"), "bin")
        CToolchain(dir, File(dir, "gcc.exe").absolutePath)
    }

    "linuxX64" -> {
        val dir = File(findToolchainDir("x86_64-unknown-linux-gnu-gcc"), "bin")
        CToolchain(dir, File(dir, "x86_64-unknown-linux-gnu-gcc").absolutePath)
    }

    "linuxArm64" -> {
        val dir = File(findToolchainDir("aarch64-unknown-linux-gnu-gcc"), "bin")
        CToolchain(dir, File(dir, "aarch64-unknown-linux-gnu-gcc").absolutePath)
    }

    else -> error("未知目标：$target")
}

private fun hostTargetName(): String {
    val os = System.getProperty("os.name").lowercase()
    val arch = System.getProperty("os.arch").lowercase()
    return when {
        os.contains("win") -> "mingwX64"
        arch.contains("aarch64") || arch.contains("arm64") -> "linuxArm64"
        else -> "linuxX64"
    }
}

private fun libraryName(target: String): String =
    if (target.startsWith("mingw")) "keel_capability_lua.dll"
    else "libkeel_capability_lua.so"

/** 默认只编当前主机目标；其它目标用 `-Pkeel.lua.targets=linuxArm64` 指定。 */
val targets: List<String> =
    (findProperty("keel.lua.targets") as String?)
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.ifEmpty { null }
        ?: listOf(hostTargetName())

val sources = cppDir.asFile.listFiles { file -> file.extension == "c" }.orEmpty()

/** 每个目标一份 thirdparty 依赖：zip 里是 include/lua 的头文件与 lib 下的 liblua.a。 */
val thirdpartyConfigs = targets.associateWith { target ->
    val name = "keelLuaNative${target.replaceFirstChar { it.uppercaseChar() }}"
    val configuration = configurations.create(name) {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false
        description = "Lua 静态库与头文件（$target）"
    }
    dependencies.add(
        configuration.name,
        "moe.lolosia.keel.thirdparty:lua-$target:$thirdpartyVersion@zip",
    )
    configuration
}

/**
 * 第三方产物的取用方式：
 * - 仓库内开发（存在 `../keel-thirdparty`）→ 直接读 `build/dist`，并由任务图自动触发
 *   `:stageLua<target>`（进而编译 Lua）；可用 `-Pkeel.thirdparty.dist=<dir>` 覆盖；
 * - 单独 clone 本目录（没有兄弟目录）→ 按 Maven 坐标解析已发布的 zip。
 */
val thirdpartyProjectDir = layout.projectDirectory.dir("../keel-thirdparty").asFile
val distOverride: File? =
    (findProperty("keel.thirdparty.dist") as String?)?.let { file(it) }
        ?: File(thirdpartyProjectDir, "build/dist").takeIf { thirdpartyProjectDir.isDirectory }

val unpackTasks = targets.associateWith { target ->
    tasks.register("keelLuaUnpack$target") {
        group = "keel"
        description = "解出 Lua 的 include/ 与 liblua.a（$target）"
        val output = layout.buildDirectory.dir("thirdparty/$target")
        outputs.dir(output)
        if (thirdpartyProjectDir.isDirectory) {
            val stage = "stageLua${target.replaceFirstChar { it.uppercaseChar() }}"
            dependsOn(gradle.includedBuild("keel-thirdparty").task(":$stage"))
        }
        doLast {
            val out = output.get().asFile
            out.deleteRecursively()
            out.mkdirs()
            if (distOverride != null) {
                val source = File(distOverride, "lua/$target")
                check(source.isDirectory) {
                    "keel.thirdparty.dist 里没有 lua/$target：${source.absolutePath}"
                }
                copy { from(File(source, "include")); into(File(out, "include")) }
                copy { from(File(source, "lib")); into(File(out, "lib")) }
            } else {
                val zip = thirdpartyConfigs.getValue(target).singleFile
                copy { from(zipTree(zip)); into(out) }
                val nested = File(out, "lib/$target")
                if (nested.isDirectory) {
                    nested.listFiles().orEmpty().forEach { file ->
                        file.renameTo(File(File(out, "lib"), file.name))
                    }
                    nested.deleteRecursively()
                }
            }
        }
    }
}

/** 把 src/lua 下的 json.lua 与 prelude.lua 生成为 C 字符串常量，避免手工转义。 */
val generatePrelude = tasks.register("keelLuaPrelude") {
    group = "keel"
    description = "把 json.lua / prelude.lua 生成为 C 头文件"
    val jsonFile = luaDir.file("json.lua").asFile
    val preludeFile = luaDir.file("prelude.lua").asFile
    val output = generatedDir.map { it.file("keel_lua_prelude.h") }
    inputs.files(jsonFile, preludeFile)
    outputs.file(output)
    doLast {
        fun escape(text: String): String = buildString {
            append('"')
            for (ch in text) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n\"\n\"")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
            append('"')
        }
        val file = output.get().asFile
        file.parentFile.mkdirs()
        file.writeText(
            buildString {
                appendLine("/* 由 keel-plugin-lua 构建生成，来源 src/lua/*.lua。 */")
                appendLine("#ifndef KEEL_LUA_PRELUDE_H")
                appendLine("#define KEEL_LUA_PRELUDE_H")
                appendLine("static const char KEEL_LUA_JSON[] =")
                appendLine(escape(jsonFile.readText()))
                appendLine(";")
                appendLine("static const char KEEL_LUA_PRELUDE[] =")
                appendLine(escape(preludeFile.readText()))
                appendLine(";")
                appendLine("#endif")
            }
        )
    }
}

val libraryTasks = targets.associateWith { target ->
    tasks.register<Exec>("keelLuaLibrary$target") {
        group = "keel"
        description = "用 K/N 自带交叉 gcc 编译 Lua 能力包（$target）"

        val toolchain = toolchainFor(target)
        val thirdparty = layout.buildDirectory.dir("thirdparty/$target")
        val outDir = outputRoot.map { it.dir("lib/$target").asFile }
        val library = outDir.map { File(it, libraryName(target)) }

        dependsOn(unpackTasks.getValue(target), generatePrelude)
        inputs.files(
            sources.toList() + listOf(
                keelAbiDir.file("keel_abi.h").asFile,
                keelAbiDir.file("keel_script.h").asFile,
                keelAbiDir.file("keel_platform.h").asFile,
                generatedDir.get().file("keel_lua_prelude.h").asFile,
            )
        )
        outputs.file(library)

        environment(
            "PATH",
            "${toolchain.binDir.absolutePath}${File.pathSeparator}${System.getenv("PATH")}",
        )
        doFirst { outDir.get().mkdirs() }
        commandLine(
            buildList {
                add(toolchain.gcc)
                add("-shared")
                if (!target.startsWith("mingw")) add("-fPIC")
                addAll(listOf("-O2", "-std=gnu99", "-Wall", "-Wextra"))
                add("-I${cppDir.asFile.absolutePath}")
                add("-I${keelAbiDir.asFile.absolutePath}")
                add("-I${generatedDir.get().asFile.absolutePath}")
                add("-I${File(thirdparty.get().asFile, "include/lua").absolutePath}")
                add("-o")
                add(library.get().absolutePath)
                addAll(sources.map { it.absolutePath })
                add(File(thirdparty.get().asFile, "lib/liblua.a").absolutePath)
                if (target.startsWith("mingw")) {
                    addAll(listOf("-lm"))
                } else {
                    addAll(listOf("-lm", "-lpthread"))
                }
            }
        )
    }
}

val generateManifest = tasks.register("keelLuaManifest") {
    group = "keel"
    description = "生成能力包的 plugin.json（lib 只列本次构建的目标）"

    val output = layout.buildDirectory.file("keel/plugin.json")
    val libs = targets.associateWith { "lib/$it/${libraryName(it)}" }
    val versionText = version.toString()
    outputs.file(output)
    doLast {
        val entries = libs.entries.joinToString(",\n") { (target, path) ->
            "    \"$target\": \"$path\""
        }
        output.get().asFile.writeText(
            """
            {
              "id": "script.lua",
              "name": "Lua Script Engine",
              "kind": "capability",
              "version": "$versionText",
              "abiVersion": 1,
              "entry": "keel_capability_entry",
              "provides": ["lua"],
              "lib": {
            $entries
              },
              "authors": ["lolosia"],
              "description": "插件内嵌 Lua 5.4 脚本引擎（静态链接）"
            }
            """.trimIndent() + "\n"
        )
    }
}

val keelLuaPackage by tasks.registering(Zip::class) {
    group = "keel"
    description = "把能力包打成 .keel（plugin.json + lib/<target>）"
    dependsOn(libraryTasks.values)
    dependsOn(generateManifest)

    archiveFileName.set("keel-plugin-lua-$version.keel")
    destinationDirectory.set(outputRoot)
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true

    from(generateManifest.map { layout.buildDirectory.file("keel/plugin.json") }) { into("") }
    targets.forEach { target ->
        from(outputRoot.map { it.dir("lib/$target") }) { into("lib/$target") }
    }
}

tasks.named("assemble") { dependsOn(keelLuaPackage) }

publishing {
    publications {
        create<MavenPublication>("keel") {
            artifactId = "keel-plugin-lua"
            artifact(keelLuaPackage) { extension = "keel" }
        }
    }
}
