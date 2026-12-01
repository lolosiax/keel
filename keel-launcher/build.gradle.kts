import moe.lolosia.keel.gradle.classpath.KeelStripTask
import moe.lolosia.keel.gradle.common.*
import org.gradle.api.Action
import org.gradle.api.publish.maven.MavenPublication

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    id("moe.lolosia.keel.classpath")
    id("moe.lolosia.keel.logger")
    // launcher 静态并入 Host，也必须带上 ABI 的 C 静态库
    id("moe.lolosia.keel.abi")
    `maven-publish`
}

// 发行入口没有自己的内嵌资源，只借用插件的 Windows 版本信息生成。
keel {
    classpath {
        target("mingwX64")
        embedClasspath = false

        windows {
            productName = "Keel Modular Web Framework"
        }
    }
}

group = "moe.lolosia.keel"
version = libs.versions.keel.get()

apply(from = "../gradle/publishing.gradle.kts")

kotlin {
    // 只有 Windows（mingwX64）在用 launcher 单 exe 功能；Linux launcher 从未实机验证过，
    // 且它静态并入 keel-host 后带上了 ktor 的静态 libcurl（缺 OpenSSL 符号）无法链接，
    // 因此 Linux 目标暂时关闭。恢复时打开下面两个目标，并补 OpenSSL 链接与实机测试。
    mingwX64 {
        binaries.executable {
            baseName = "keel"
            entryPoint = "moe.lolosia.keel.launcher.main"
        }
    }
    // linuxArm64 {
    //     binaries.executable {
    //         baseName = "keel"
    //         entryPoint = "moe.lolosia.keel.launcher.main"
    //     }
    // }
    // linuxX64 {
    //     binaries.executable {
    //         baseName = "keel"
    //         entryPoint = "moe.lolosia.keel.launcher.main"
    //     }
    // }

    sourceSets {
        all {
            languageSettings.optIn("kotlinx.cinterop.ExperimentalForeignApi")
        }
        commonMain.dependencies {
            // 单文件发行版：Host 以静态链接方式并入 launcher 可执行文件
            api("moe.lolosia.keel:keel-host:${libs.versions.keel.get()}")
        }
    }
}

// ——— 预编译 launcher 发行包 ———
// `moe.lolosia.keel.plugin` 的单 exe 产出按 target / buildType 解析这里的包：
// DEBUG → keel-launcher-dev-<target>，RELEASE → keel-launcher-bin-<target>。
// 暂只发布 Windows：Linux launcher 未实机验证、且链接缺 OpenSSL（见上）。
val launcherTargets = listOf("mingwX64")

fun registerLauncherPackage(target: String, release: Boolean): TaskProvider<Zip> {
    val suffix = target.replaceFirstChar { it.uppercaseChar() }
    val kind = if (release) "release" else "debug"
    val taskName = "keelLauncherPackage" + (if (release) "Release" else "") + suffix
    // K/N 在非 Windows 目标上给可执行文件加 `.kexe` 后缀
    val fileName = if (target.startsWith("mingw")) "keel.exe" else "keel.kexe"

    // strip 任务要在 Zip 的配置块之外注册（Gradle 9 不允许嵌套 register）
    val stripTask = if (release) {
        tasks.register(
            "keelLauncherStrip$suffix",
            KeelStripTask::class.java,
            Action<KeelStripTask> {
                group = "keel"
                description = "去掉 $target release launcher 的符号表"
                dependsOn("link${kind.replaceFirstChar { it.uppercaseChar() }}Executable$suffix")
                inputFile.set(layout.buildDirectory.file("bin/$target/releaseExecutable/$fileName"))
                this.target.set(target)
                outputDirectory.set(layout.buildDirectory.dir("generated/keel/launcher-strip/$target"))
            },
        )
    } else {
        null
    }

    return tasks.register(taskName, Zip::class.java) {
        group = "keel"
        description = "打包 $target 的 $kind launcher，供单 exe 注入"
        dependsOn("link${kind.replaceFirstChar { it.uppercaseChar() }}Executable$suffix")
        if (stripTask != null) {
            // K/N 的 release 产物仍带符号表；打包前 strip，注入后不会留下失效指针
            dependsOn(stripTask)
            from(stripTask.flatMap { it.outputDirectory }) { include("keel*") }
        } else {
            from(layout.buildDirectory.dir("bin/$target/debugExecutable")) { include("keel*") }
        }
        archiveFileName.set(
            if (release) "keel-launcher-$target.zip" else "keel-launcher-dev-$target.zip"
        )
        destinationDirectory.set(layout.buildDirectory.dir("keel"))
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
}

val launcherPackages = launcherTargets.associateWith { target ->
    registerLauncherPackage(target, release = false)
}
val launcherReleasePackages = launcherTargets.associateWith { target ->
    registerLauncherPackage(target, release = true)
}

publishing {
    publications {
        launcherTargets.forEach { target ->
            val suffix = target.replaceFirstChar { it.uppercaseChar() }
            create<MavenPublication>("launcher$suffix") {
                artifactId = "keel-launcher-dev-$target"
                artifact(launcherPackages.getValue(target))
            }
            create<MavenPublication>("launcherRelease$suffix") {
                // Windows 文件系统大小写不敏感，`keel-launcher-<target>` 会和 KMP 目标发布
                // （`keel-launcher-mingwx64`）撞同一目录，模块元数据对不上；加 -bin 区分。
                artifactId = "keel-launcher-bin-$target"
                artifact(launcherReleasePackages.getValue(target))
            }
        }
    }
}
