package moe.lolosia.keel.gradle.plugin

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/**
 * 插件 api 子工程（发布契约 klib）。
 *
 * 公共 API 产物由 impl 工程的 KSP 生成，再用 `keelApiGenerate` 同步到本工程的
 * `build/generated/keel/api`。这个插件只负责：目标集合、把生成目录挂进源集、
 * 发布配置与编译顺序，工程脚本里不再重复写这些。
 *
 * ```kotlin
 * plugins {
 *     alias(libs.plugins.kotlin.multiplatform)
 *     alias(libs.plugins.kotlin.serialization)
 *     id("moe.lolosia.keel.plugin.api")
 * }
 * ```
 */
class KeelPluginApiPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        // 契约 klib 统一以框架坐标发布；版本跟随 impl 所在构建
        project.group = "moe.lolosia.keel"
        project.version = project.rootProject.version

        project.pluginManager.apply("maven-publish")
        // 发布仓库统一走仓库根的脚本；api 子工程与 impl 同属一个构建
        val publishingScript = project.rootProject.projectDir.parentFile
            .resolve("gradle/publishing.gradle.kts")
        if (publishingScript.isFile) {
            project.apply(mapOf("from" to publishingScript))
        }

        project.plugins.withId("org.jetbrains.kotlin.multiplatform") {
            val multiplatform = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
            // 与 keel-api 一致的目标集合：klib 要被各插件在这三个目标上链接
            STANDARD_TARGETS.forEach { name ->
                when (name) {
                    "mingwX64" -> multiplatform.mingwX64()
                    "linuxX64" -> multiplatform.linuxX64()
                    "linuxArm64" -> multiplatform.linuxArm64()
                }
            }
            // JVM 调试回路：契约 api 工件也要有 jvm 变体供消费方编译
            if ((project.findProperty("keel.jvmDebug") as String?)?.toBooleanStrictOrNull() == true) {
                multiplatform.jvm()
            }

            val commonMain = multiplatform.sourceSets.getByName("commonMain")
            // 由 impl 的 keelApiGenerate 从 KSP 产物同步过来（构建产物，不入库）
            commonMain.kotlin.srcDir(project.layout.buildDirectory.dir("generated/keel/api"))
            commonMain.dependencies {
                api("moe.lolosia.keel:keel-api:${project.version}")
            }
        }

        // 生成目录在构建期才有内容：编译与打源包的任务显式依赖 impl 的 keelApiGenerate
        project.tasks.matching {
            it.name.startsWith("compileKotlin") ||
                it.name.endsWith("KotlinMetadata") ||
                it.name.lowercase().endsWith("sourcesjar")
        }.configureEach { task ->
            task.dependsOn(project.rootProject.tasks.matching { it.name == "keelApiGenerate" })
        }
    }

    private companion object {
        val STANDARD_TARGETS = listOf("mingwX64", "linuxArm64", "linuxX64")
    }
}
