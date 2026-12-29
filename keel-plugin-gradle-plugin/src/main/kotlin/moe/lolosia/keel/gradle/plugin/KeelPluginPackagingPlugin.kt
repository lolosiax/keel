package moe.lolosia.keel.gradle.plugin

import com.google.devtools.ksp.gradle.KspExtension
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import moe.lolosia.keel.gradle.classpath.KeelStripTask
import moe.lolosia.keel.gradle.common.KeelExtension
import moe.lolosia.keel.gradle.logger.KeelLoggerExtension
import moe.lolosia.keel.gradle.logger.KeelLoggerGradlePlugin
import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.CopySpec
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.bundling.Zip
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.SharedLibrary
import java.util.*

/**
 * `.keel` 插件打包：
 *
 * ```
 * hello-0.1.0.keel
 *   plugin.json
 *   lib/<target>/<sharedLib>
 *   resources/...
 * ```
 *
 * 与普通 exe/dll/so 的 `classpath.zip` 嵌入是两条独立链路：
 * 插件构建不再把资源链接进动态库，而是作为包的一部分。
 */
class KeelPluginPackagingPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        // ABI 静态库由这里统一注入：插件工程只写 moe.lolosia.keel.plugin，不手动加 linkerOpts
        project.pluginManager.apply("moe.lolosia.keel.abi")
        // Worker 入口（keel_plugin_worker_main）由 KSP 生成，插件工程不手写这段胶水代码
        project.pluginManager.apply("com.google.devtools.ksp")
        // 日志调用改写：插件工程不手动加 id("moe.lolosia.keel.logger")
        project.plugins.apply(KeelLoggerGradlePlugin::class.java)

        val root = KeelExtension.of(project)
        val extension = root.register(KeelPluginExtension(project))
        // 兼容旧写法：keelPlugin { } 与 keel { plugin { } } 是同一个对象
        project.extensions.add("keelPlugin", extension)
        val manifest = project.file(extension.manifest)

        // 位置表首行必须与运行期 HELLO 的模块名一致：插件运行期只拿得到 manifest id，
        // 所以编译期的 debugModule 也用它，而不是 Gradle 工程名。
        root.get(KeelLoggerExtension::class.java).debugModule.set(readManifestId(manifest) ?: project.name)

        // 构建期把 git sha / 提交时间合并进 plugin.json；不改仓库里的源文件
        val processedManifest = project.layout.buildDirectory.file("generated/keel/plugin.json")
        // 实际打进包的 lib 条目：<target> → lib/<target>/<产物文件名>。
        // 源 manifest 里的 lib 表是手写的，跨目标构建时容易漏；打包时以这里为准补齐。
        val libEntries = project.objects.mapProperty(String::class.java, String::class.java)
        val processManifest = project.tasks.register("keelProcessManifest") { task ->
            task.group = "keel"
            task.description = "把构建信息（git sha / 提交时间）合并进 plugin.json"
            val source = manifest
            val root = project.projectDir
            val providers = project.providers
            task.inputs.file(source)
            task.inputs.property("keel.libEntries", libEntries)
            task.outputs.file(processedManifest)
            task.doLast {
                require(source.isFile) { "keelPlugin.manifest 不存在：$source" }
                fun git(vararg args: String): String = runCatching {
                    providers.exec {
                        it.workingDir = root
                        it.commandLine("git", *args)
                    }.standardOutput.asText.get().trim()
                }.getOrDefault("")

                val sha = git("rev-parse", "--short", "HEAD").ifBlank { "unknown" }
                val commitTime = git("log", "-1", "--format=%cI").ifBlank { "unknown" }

                @Suppress("UNCHECKED_CAST")
                val json = JsonSlurper().parse(source) as Map<String, Any?>
                @Suppress("UNCHECKED_CAST")
                val declaredLib = (json["lib"] as? Map<*, *>)
                    ?.entries
                    ?.associate { it.key.toString() to it.value.toString() }
                    .orEmpty()
                val merged = json + mapOf(
                    "buildInfo" to mapOf(
                        "gitSha" to sha,
                        "commitTime" to commitTime,
                    ),
                    // 包内实际带着哪些目标就以哪些为准；未构建任何 sharedLib 时才回退源文件
                    "lib" to libEntries.get().ifEmpty { declaredLib },
                )
                val out = processedManifest.get().asFile
                out.parentFile.mkdirs()
                out.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(merged)) + "\n")
            }
        }

        /**
         * 注册一个打包任务。
         *
         * `keelPackage` 供 `keelRun` / 本地调试（默认 DEBUG）；
         * `keelPackageRelease` 供单 exe bundle 与发布（release sharedLib + strip）。
         */
        fun registerPackage(name: String, description: String): TaskProvider<Zip> {
            // 两个任务共用目录：release 包加后缀，避免同一次构建里互相覆盖
            val suffix = if (name.endsWith("Release")) "-release" else ""
            return project.tasks.register(name, Zip::class.java) { task ->
                task.group = "keel"
                task.description = description
                task.archiveFileName.set(
                    project.provider {
                        val base = extension.packageName ?: "${project.name}-${project.version}.keel"
                        if (suffix.isEmpty()) base else base.removeSuffix(".keel") + "$suffix.keel"
                    }
                )
                task.destinationDirectory.set(project.layout.buildDirectory.dir("keel"))
                task.isPreserveFileTimestamps = false
                task.isReproducibleFileOrder = true
                task.duplicatesStrategy = DuplicatesStrategy.EXCLUDE

                task.dependsOn(processManifest)
                task.from(processedManifest, Action<CopySpec> { it.into("") })

                task.from(project.file("src/commonMain/resources"), Action<CopySpec> {
                    it.into("resources")
                    it.exclude("plugin.json")
                })
                task.from(project.file("src/nativeMain/resources"), Action<CopySpec> {
                    it.into("resources")
                })
                task.from(extension.resources.map { project.file(it) }, Action<CopySpec> {
                    it.into("resources")
                })
            }
        }

        val packageTask = registerPackage("keelPackage", "把插件打成 .keel（调试构建，供 keelRun）")
        val releasePackageTask = registerPackage(
            "keelPackageRelease",
            "把插件打成 .keel（release 构建 + strip，供单 exe / 发布）",
        )

        // 单 exe 产出（默认关闭）：与 .keel 打包互不影响，显式开启后额外注入 launcher
        project.pluginManager.apply("moe.lolosia.keel.bundle")

        project.plugins.withId("org.jetbrains.kotlin.multiplatform") {
            // 目标与 sharedLib 由插件统一建，插件工程不再手写 kotlin { ... }。
            // 必须在这里（脚本执行前）创建：KSP 只为已存在的目标建 kspKotlin<Target>。
            // Windows-only 的插件（expect/actual 只有 mingw 实现）在 gradle.properties 里
            // 设 `keel.standardTargets=false`，自己声明目标。
            val kotlin = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
            val standardTargets = (project.findProperty("keel.standardTargets") as String?)
                ?.toBooleanStrictOrNull() ?: true
            if (standardTargets) {
                STANDARD_TARGETS.forEach { name ->
                    when (name) {
                        "mingwX64" -> kotlin.mingwX64()
                        "linuxX64" -> kotlin.linuxX64()
                        "linuxArm64" -> kotlin.linuxArm64()
                    }
                }
                kotlin.targets.withType(KotlinNativeTarget::class.java).configureEach { target ->
                    if (target.name !in STANDARD_TARGETS) return@configureEach
                    // 默认 baseName 就是 project.name，与原来的手写写法一致
                    if (target.binaries.none { it is SharedLibrary }) target.binaries.sharedLib()
                }
            }
            // 默认层级模板要到 lifecycle 阶段才建这个源集，但 database 插件与本插件
            // 都要在 afterEvaluate 里给它加依赖，所以先用脚本里同样的 accessor 建出来
            kotlin.sourceSets.maybeCreate("nativeMain")

            // JVM 调试目标必须在这里创建：KSP 在自己的 afterEvaluate 里按已存在的目标建
            // `kspJvm` 配置，晚于这里就来不及挂处理器了。
            val jvmDebug = (project.findProperty("keel.jvmDebug") as String?)
                ?.toBooleanStrictOrNull() ?: false
            if (jvmDebug) kotlin.jvm()

            configureApiSync(project)

            // KSP 在自己的 afterEvaluate 里创建 `ksp<target>` 配置并固定处理器 classpath，
            // 处理器依赖必须赶在那一刻挂上，所以这里用 configureEach 而不是 afterEvaluate。
            // 目标在 apply 阶段就建好了，回调触发时脚本里的 version 还没赋值，
            // 因此坐标必须延迟到解析时再拼（否则拿到的是 `unspecified`）。
            val processorVersion = project.providers.provider {
                extension.keelVersion ?: project.version.toString()
            }
            project.configurations.configureEach { configuration ->
                if (!extension.enabled) return@configureEach
                val isJvmKsp = jvmDebug && configuration.name == "kspJvm"
                if (nativeTargetOf(project, configuration.name) == null && !isJvmKsp) return@configureEach
                configuration.dependencies.addLater(
                    processorVersion.map {
                        project.dependencies.create("moe.lolosia.keel.toolchain:keel-plugin-ksp:$it")
                    }
                )
                // 注解路由：生成 KeelPluginRoutes（keel-plugin-ksp 的 Worker 入口会引用它）
                configuration.dependencies.addLater(
                    processorVersion.map {
                        project.dependencies.create("moe.lolosia.keel.toolchain:keel-router-ksp:$it")
                    }
                )
                // AI 工具：扫描 @Tool 方法 → 各目标 generatedTools()（没有 @Tool 时不生成任何代码）
                configuration.dependencies.addLater(
                    processorVersion.map {
                        project.dependencies.create("moe.lolosia.keel.toolchain:keel-ai-ksp:$it")
                    }
                )
            }

            project.afterEvaluate {
                if (!extension.enabled || !extension.autoStandardDependencies) return@afterEvaluate
                val version = extension.keelVersion ?: project.version.toString()
                kotlin.sourceSets.getByName("commonMain").dependencies {
                    api("moe.lolosia.keel:keel-api:$version")
                }
                // 插件实现里常见的实验性 API（C 互操作 / uuid / 时间 / base64）
                kotlin.sourceSets.all { sourceSet ->
                    STANDARD_OPT_INS.forEach { sourceSet.languageSettings.optIn(it) }
                }
                // plugin.json 声明 requires: ["database"] 时补数据库门面依赖
                // （门面在 commonMain，Native 与 JVM 调试回路共用同一份 API）
                if (readRequires(manifest).contains("database")) {
                    kotlin.sourceSets.getByName("commonMain").dependencies {
                        api("moe.lolosia.keel:keel-database-api:$version")
                    }
                }
            }

            project.afterEvaluate {
                if (extension.enabled && extension.autoAddClasspathFull) {
                    val version = extension.keelVersion ?: project.version.toString()
                    val configuration = project.configurations.findByName("commonMainImplementation")
                    if (configuration != null) {
                        project.dependencies.add(
                            configuration.name,
                            "moe.lolosia.keel:keel-classpath-full:$version",
                        )
                    } else {
                        project.logger.warn(
                            "未找到 commonMainImplementation，跳过自动添加 keel-classpath-full"
                        )
                    }
                }
            }

            project.afterEvaluate {
                if (!extension.enabled) return@afterEvaluate
                // 命令行属性优先于工程里写死的值
                (project.findProperty("keel.buildType") as String?)?.let { extension.buildType = it }

                val kotlin = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
                val selected = extension.selectedTargets().ifEmpty { listOf(hostTargetName()) }

                kotlin.targets.withType(KotlinNativeTarget::class.java).configureEach { target ->
                    if (target.name !in selected) return@configureEach

                    target.binaries.withType(SharedLibrary::class.java).configureEach { binary ->
                        // manifest 的 lib 条目按实际产物补全，避免手写表漏目标
                        libEntries.put(target.name, "lib/${target.name}/${binary.outputFile.name}")
                        val isRelease = binary.buildType.name.equals("RELEASE", ignoreCase = true)
                        val packageFor = when {
                            isRelease -> releasePackageTask
                            binary.buildType.name.equals(extension.buildType, ignoreCase = true) -> packageTask
                            else -> return@configureEach
                        }
                        if (isRelease) {
                            // release 产物仍带 COFF / ELF 符号表，打包前显式 strip
                            val suffix = target.name.replaceFirstChar { it.uppercaseChar() } +
                                binary.name.replaceFirstChar { it.uppercaseChar() }
                            val stripTask = project.tasks.register(
                                "keelStrip$suffix",
                                KeelStripTask::class.java,
                            ) { strip ->
                                strip.group = "keel"
                                strip.description = "去掉 ${target.name} release sharedLib 的符号表"
                                strip.inputFile.set(
                                    project.layout.file(binary.linkTaskProvider.flatMap { it.outputFile })
                                )
                                // layout.file(provider) 不带任务依赖；干净构建时必须显式依赖 link
                                strip.dependsOn(binary.linkTaskProvider)
                                strip.target.set(target.name)
                                strip.outputDirectory.set(
                                    project.layout.buildDirectory.dir(
                                        "generated/keel/strip/${target.name}/${binary.name}"
                                    )
                                )
                            }
                            packageFor.configure { task ->
                                task.dependsOn(stripTask)
                                task.from(
                                    stripTask.flatMap { it.outputDirectory },
                                    Action<CopySpec> { it.into("lib/${target.name}") },
                                )
                            }
                        } else {
                            packageFor.configure { task ->
                                task.dependsOn(binary.linkTaskProvider)
                                task.from(
                                    binary.linkTaskProvider.flatMap { it.outputFile },
                                    Action<CopySpec> { it.into("lib/${target.name}") },
                                )
                            }
                        }
                    }
                }
            }
        }

        // 运行期工件：插件包之外的 .keel（能力包 / 依赖插件）与 Host
        val runConfiguration = project.configurations.create("keelRunPlugins") { configuration ->
            configuration.isCanBeConsumed = false
            configuration.isCanBeResolved = true
            configuration.isVisible = false
            configuration.description = "keelRun 额外加载的 .keel 工件"
        }
        val hostConfiguration = project.configurations.create("keelHost") { configuration ->
            configuration.isCanBeConsumed = false
            configuration.isCanBeResolved = true
            configuration.isVisible = false
            configuration.description = "keelRun 使用的 Host 可执行包"
        }

        project.afterEvaluate {
            if (!extension.enabled) return@afterEvaluate

            val version = extension.keelVersion ?: project.version.toString()
            val target = hostTargetName()

            // plugin.json 的 requires 自动映射成同名能力包，版本与本插件一致
            val explicit = extension.runPlugins.toMutableList()
            readRequires(manifest).forEach { id ->
                val artifact = CAPABILITY_ARTIFACTS[id]
                if (artifact == null) {
                    project.logger.warn(
                        "plugin.json 的 requires 里有未登记的能力：$id；" +
                            "请在 keel { plugin { runPlugin(...) } } 里显式提供对应 .keel"
                    )
                    return@forEach
                }
                if (explicit.none { it.contains(":${artifact.name}:") }) {
                    explicit += "${artifact.group}:${artifact.name}:$version@keel"
                }
            }
            explicit.forEach { coordinate ->
                project.dependencies.add(runConfiguration.name, coordinate)
            }

            val hostProperty = (project.findProperty("keel.run.host") as String?)
                ?: extension.runHostExecutable
            if (hostProperty == null) {
                project.dependencies.add(
                    hostConfiguration.name,
                    "moe.lolosia.keel:keel-host-dev-$target:$version@zip",
                )
            }

            val port = (project.findProperty("keel.run.port") as String?)?.trim()?.ifEmpty { null }
                ?: extension.runPort?.toString()
                ?: "off"
            if (port != "off" && port.toIntOrNull()?.let { it in 0..65535 } != true) {
                throw GradleException("keel.run.port 只支持 0..65535 或 off，当前：$port")
            }
            val serveMillis = (project.findProperty("keel.run.serveMs") as String?)?.toLongOrNull()
                ?: extension.runServeMillis

            // 运行目录只组装一次；Host 与插件分开准备，避免改插件时重写正在占用的可执行文件
            val runWorkDir = project.file(extension.runWorkDir)
            val prepareHost = project.tasks.register("keelPrepareHost", KeelPrepareHostTask::class.java) { task ->
                task.group = "keel"
                task.description = "解出运行用的 Host（不启动）"
                task.hostArchive.from(hostConfiguration)
                hostProperty?.let { path ->
                    task.hostExecutable.set(project.layout.projectDirectory.file(path))
                }
                task.hostDirectory.set(runWorkDir.resolve("host"))
            }

            val prepareRun = project.tasks.register("keelPrepareRun", KeelPrepareRunTask::class.java) { task ->
                task.group = "keel"
                task.description = "构建并组装 build/keel-run（不启动 Host）"
                task.dependsOn(packageTask, prepareHost)
                task.pluginPackages.from(packageTask.flatMap { it.archiveFile })
                task.extraArtifacts.from(runConfiguration)
                task.extraPluginFiles.set(extension.runPluginFiles.map { project.file(it).absolutePath })
                // 额外产物是 @Internal，改了对方包也必须重新拷贝
                task.outputs.upToDateWhen { false }
                task.runDirectory.set(runWorkDir)
                task.pluginsDirectory.set(runWorkDir.resolve("plugins"))
                task.debugDirectory.set(runWorkDir.resolve("debug"))
                // 本插件自己的位置表；debug 关闭时目录为空，任务照常通过
                task.debugFiles.from(
                    project.fileTree(project.layout.buildDirectory.dir("keel-debug")) {
                        it.include("*.keel-debug")
                    }
                )
                // 本地 Host 的位置表：调试 Host 源码时 IDE 需要它来反查 locationId
                val hostDebugDir = (project.findProperty("keel.run.host.debug") as String?)
                    ?: extension.runHostDebugDir
                hostDebugDir?.let { path ->
                    task.debugFiles.from(
                        project.fileTree(project.file(path)) { it.include("*.keel-debug") }
                    )
                }
                task.configTemplates.from(
                    project.fileTree("dev/config/plugins") { it.include("*.yaml") }
                )
                if (project.file("dev/data").isDirectory) {
                    task.dataTemplate.set(project.layout.projectDirectory.dir("dev/data"))
                }
            }

            project.tasks.register("keelRun", KeelRunTask::class.java) { task ->
                task.group = "keel"
                task.description = "构建插件并启动 Host（集成测试，类似 runServer）"
                task.dependsOn(prepareRun)
                task.runDirectory.set(runWorkDir)
                task.port.set(port)
                serveMillis?.let { task.serveMillis.set(it) }
                task.environment.set(extension.runEnvironment)
                task.arguments.set(extension.runArguments)
            }

            // JVM 调试回路：开发清单 + keelRunJvm
            val jvmDebug = (project.findProperty("keel.jvmDebug") as String?)
                ?.toBooleanStrictOrNull() ?: false
            if (jvmDebug) {
                val kotlinExt = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
                val jvmCompilation = kotlinExt.targets.getByName("jvm").compilations.getByName("main")
                val manifestId = readManifestId(manifest) ?: project.name
                val devPluginsRootFile =
                    project.layout.buildDirectory.dir("keel-dev/plugins").get().asFile
                val devPluginsDir = java.io.File(devPluginsRootFile, manifestId)
                val devPluginsPath = devPluginsRootFile.absolutePath

                val devManifest = project.tasks.register("keelJvmDevManifest") { task ->
                    task.group = "keel"
                    task.description = "生成 JVM 调试清单（plugin.json + classpath.txt）"
                    task.dependsOn("jvmMainClasses")
                    val outDir = devPluginsDir
                    val sourceManifest = manifest
                    val mainClass = extension.jvmMainClass
                    val runtime = project.configurations.findByName("jvmRuntimeClasspath")
                    val outputDirs = jvmCompilation.output.classesDirs.files
                    val resourcesDir = jvmCompilation.output.resourcesDir
                    task.doLast {
                        val out = outDir
                        out.mkdirs()
                        @Suppress("UNCHECKED_CAST")
                        val base = JsonSlurper().parse(sourceManifest) as Map<String, Any?>
                        val merged = LinkedHashMap(base)
                        mainClass?.let { merged["mainClass"] = it }
                        merged["protocolVersion"] = 1
                        out.resolve("plugin.json").writeText(
                            JsonOutput.prettyPrint(JsonOutput.toJson(merged)),
                        )
                        val lines = LinkedHashSet<String>()
                        outputDirs.forEach { lines += it.absolutePath }
                        resourcesDir?.let { lines += it.absolutePath }
                        runtime?.files?.forEach { lines += it.absolutePath }
                        out.resolve("classpath.txt").writeText(lines.joinToString("\n"))
                    }
                }

                val sourceRuntime = project.configurations.getByName("jvmRuntimeClasspath")
                val jvmHostConfiguration = project.configurations.create("keelJvmHost") { configuration ->
                    configuration.isCanBeConsumed = false
                    configuration.isCanBeResolved = true
                    configuration.isVisible = false
                    configuration.description = "keelRunJvm 使用的 Host（JVM 调试版）"
                    configuration.attributes { attributes ->
                        sourceRuntime.attributes.keySet().forEach { attributeKey ->
                            @Suppress("UNCHECKED_CAST")
                            val key = attributeKey as org.gradle.api.attributes.Attribute<Any>
                            val value = sourceRuntime.attributes.getAttribute(key)
                            if (value != null) attributes.attribute(key, value)
                        }
                    }
                }
                project.dependencies.add("keelJvmHost", "moe.lolosia.keel:keel-host:$version")

                project.tasks.register("keelRunJvm", JavaExec::class.java) { task ->
                    task.group = "keel"
                    task.description = "启动 JVM 调试 Host 并加载当前插件（不触发 Native 编译）"
                    task.dependsOn(devManifest)
                    task.mainClass.set("moe.lolosia.keel.host.jvm.JvmMainKt")
                    task.classpath = jvmHostConfiguration
                    task.args(
                        "--dev-plugins", devPluginsPath,
                        "--http=$port",
                        "--serve",
                    )
                    // 把 Gradle 的 stdin 转给 Host，`help` / `stop` 等控制台命令才能用
                    task.standardInput = System.`in`
                    task.workingDir = project.projectDir
                }

                // jvm-debug fat jar：丢进任一 JVM 调试 Host 的 plugins/ 即可加载。
                // 与 .keel 共用同一份 plugin.json / 入口 / 资源；排除跨 ClassLoader ABI 与 stdlib。
                val jvmDebugBase = project.provider {
                    (extension.packageName?.removeSuffix(".keel") ?: "${project.name}-${project.version}")
                }
                project.tasks.register("keelJvmDebugJar", Jar::class.java) { task ->
                    task.group = "keel"
                    task.description = "打包可丢进 plugins/ 的 jvm-debug fat jar（供下游插件联调）"
                    task.dependsOn(devManifest)
                    task.archiveFileName.set(jvmDebugBase.map { "$it-jvm-debug.jar" })
                    task.destinationDirectory.set(project.layout.buildDirectory.dir("keel"))
                    task.duplicatesStrategy = DuplicatesStrategy.EXCLUDE
                    task.from(devPluginsDir) { it.include("plugin.json") }
                    task.from(jvmCompilation.output.classesDirs)
                    // 插件资源按 plugin.json 的 `resources` 前缀放置，与 .keel 包一致；
                    // 开发目录模式（classpath.txt）则直接用 resources 目录本身作为根。
                    jvmCompilation.output.resourcesDir?.let { resourcesDir ->
                        task.from(resourcesDir) {
                            it.into("resources")
                            it.exclude("plugin.json")
                        }
                    }
                    val externals = project.provider {
                        sourceRuntime.files
                            .filter { file ->
                                val name = file.name
                                // parent-first：由 Host 的 App ClassLoader 提供，jar 内不能带副本
                                !name.startsWith("keel-abi-jvm") && !name.startsWith("kotlin-stdlib")
                            }
                            .map { file -> if (file.isDirectory) file else project.zipTree(file) }
                    }
                    task.from(externals)
                    task.exclude(
                        "META-INF/MANIFEST.MF",
                        "META-INF/*.SF",
                        "META-INF/*.DSA",
                        "META-INF/*.RSA",
                    )
                }

                project.tasks.register("keelJvmDebugSourcesJar", Jar::class.java) { task ->
                    task.group = "keel"
                    task.description = "打包 jvm-debug 的源码 jar（供下游在 IDE 里进入上游插件源码）"
                    task.archiveFileName.set(jvmDebugBase.map { "$it-jvm-debug-sources.jar" })
                    task.destinationDirectory.set(project.layout.buildDirectory.dir("keel"))
                    task.from("src/commonMain/kotlin")
                    task.from("src/jvmMain/kotlin")
                }

                // 发布接线：调试 jar 以 classifier 挂在 `.keel` publication 上随正常发布一起走；
                // 另建一个只含调试 jar 的 publication，提供 publishJvmDebug*，重发调试包不触发 Native 打包。
                val debugJar = project.tasks.named("keelJvmDebugJar")
                val debugSourcesJar = project.tasks.named("keelJvmDebugSourcesJar")
                project.plugins.withId("maven-publish") {
                    val publishing = project.extensions.getByType(PublishingExtension::class.java)
                    val keelPublication = publishing.publications.findByName("keel")
                    if (keelPublication is MavenPublication) {
                        keelPublication.artifact(debugJar) { artifact ->
                            artifact.classifier = "jvm-debug"
                            artifact.extension = "jar"
                        }
                        keelPublication.artifact(debugSourcesJar) { artifact ->
                            artifact.classifier = "jvm-debug-sources"
                            artifact.extension = "jar"
                        }

                        publishing.publications.create("jvmDebug", MavenPublication::class.java) { publication ->
                            publication.groupId = keelPublication.groupId
                            publication.artifactId = keelPublication.artifactId
                            publication.version = keelPublication.version
                            publication.artifact(debugJar) { artifact ->
                                artifact.classifier = "jvm-debug"
                                artifact.extension = "jar"
                            }
                            publication.artifact(debugSourcesJar) { artifact ->
                                artifact.classifier = "jvm-debug-sources"
                                artifact.extension = "jar"
                            }
                        }
                        project.tasks.register("publishJvmDebug") { task ->
                            task.group = "keel"
                            task.description = "只发布 jvm-debug 工件（不触发 Native 打包）"
                            task.dependsOn("publishJvmDebugPublication")
                        }
                        project.tasks.register("publishJvmDebugToMavenLocal") { task ->
                            task.group = "keel"
                            task.description = "只把 jvm-debug 工件发到本机 ~/.m2（不触发 Native 打包）"
                            task.dependsOn("publishJvmDebugPublicationToMavenLocal")
                        }
                    }
                }
            }
        }
    }

    /**
     * api 子工程存在时，把 `@PublicApi` 产物从 impl 的构建目录同步过去。
     *
     * KSP 只能写一个目录；api 模块需要它落在自己的构建目录里，IDE 才会标成源根。
     * 用 Sync 而不是让 KSP 直接写 api/build：`api:clean` 后会重新拷贝，KSP 仍可 UP-TO-DATE。
     */
    private fun configureApiSync(project: Project) {
        // settings 里 api 目录的工程名不固定（rbac 是 keel-plugin-rbac-api），按目录识别
        val apiProject = project.rootProject.allprojects.firstOrNull {
            it !== project && it.projectDir == project.file("api")
        } ?: return

        val generatedApi = project.layout.buildDirectory.dir("generated/keel/api")
        project.extensions.configure(KspExtension::class.java) { ksp ->
            ksp.arg("keel.api.dir", generatedApi.get().asFile.absolutePath)
        }

        val hostKspTask = "kspKotlin" + hostTargetName().replaceFirstChar { it.uppercaseChar() }
        project.tasks.register("keelApiGenerate", Sync::class.java) { sync ->
            sync.group = "keel"
            sync.description = "把 @PublicApi 的镜像 / 代理 / Key / 访问器同步到 api/build/generated/keel/api"
            sync.dependsOn(hostKspTask)
            sync.from(generatedApi)
            sync.into(apiProject.layout.buildDirectory.dir("generated/keel/api"))
        }
    }

    /**
     * `kspMingwX64` / `kspLinuxArm64` 这类配置对应的 native 目标；不是则返回 null。
     *
     * KSP 的命名规则是 `ksp` + 目标名（首字母大写）。
     */
    private fun nativeTargetOf(project: Project, configurationName: String): KotlinNativeTarget? {
        if (!configurationName.startsWith("ksp")) return null
        val targetName = configurationName.removePrefix("ksp").replaceFirstChar { it.lowercaseChar() }
        if (targetName.isEmpty()) return null
        val kotlin = project.extensions.findByType(KotlinMultiplatformExtension::class.java) ?: return null
        return kotlin.targets.findByName(targetName) as? KotlinNativeTarget
    }

    /** 读取 `plugin.json` 的 `id`；文件缺失 / 格式不对时返回 null。 */
    private fun readManifestId(manifest: java.io.File): String? {
        if (!manifest.isFile) return null
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            val json = JsonSlurper().parse(manifest) as Map<String, Any?>
            (json["id"] as? String)?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /** 读取 `plugin.json` 的 `requires`；文件缺失 / 格式不对时按空列表处理。 */
    private fun readRequires(manifest: java.io.File): List<String> {
        if (!manifest.isFile) return emptyList()
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            val json = JsonSlurper().parse(manifest) as Map<String, Any?>
            (json["requires"] as? List<*>).orEmpty().filterIsInstance<String>()
        }.getOrDefault(emptyList())
    }

    private companion object {
        /** 所有插件统一产出的目标；api 工件也按这三份发布。 */
        val STANDARD_TARGETS = listOf("mingwX64", "linuxArm64", "linuxX64")

        /** 插件实现共用的实验性 API opt-in。 */
        val STANDARD_OPT_INS = listOf(
            "kotlinx.cinterop.ExperimentalForeignApi",
            "kotlin.uuid.ExperimentalUuidApi",
            "kotlin.time.ExperimentalTime",
            "kotlin.io.encoding.ExperimentalEncodingApi",
        )

        /** 能力 id 对应的 Maven 坐标；插件与能力包的 group 不同。 */
        private data class CapabilityArtifact(val group: String, val name: String)

        /** `requires` 里的能力 id → 运行期要加的 `.keel` 工件。 */
        val CAPABILITY_ARTIFACTS = mapOf(
            "database" to CapabilityArtifact("moe.lolosia.keel", "keel-database-mariadb"),
            "lua" to CapabilityArtifact("moe.lolosia.keel", "keel-plugin-lua"),
            "image" to CapabilityArtifact("moe.lolosia.keel.plugins", "keel-plugin-image"),
            "basic-biz" to CapabilityArtifact("moe.lolosia.keel.plugins", "keel-plugin-basic-biz"),
            "rbac" to CapabilityArtifact("moe.lolosia.keel.plugins", "keel-plugin-basic-rbac"),
            "ai" to CapabilityArtifact("moe.lolosia.keel.plugins", "keel-plugin-ai"),
        )
    }
}
