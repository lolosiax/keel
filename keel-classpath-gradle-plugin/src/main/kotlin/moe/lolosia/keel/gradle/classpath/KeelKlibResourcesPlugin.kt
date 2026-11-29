package moe.lolosia.keel.gradle.classpath

import moe.lolosia.keel.gradle.common.KeelExtension
import org.gradle.api.Action
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.CopySpec
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.bundling.Zip
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

/**
 * 让 Kotlin/Native 的 klib 携带资源。
 *
 * `mingwX64Klib` / `linuxX64Klib` / `linuxArm64Klib` 都是普通的 Gradle `Zip`
 * 任务，直接把资源追加到 `default/resources/` 即可。klib 随 Maven 工件发布后，
 * 消费方拿到的 klib 里就带着这份资源，不会出现「库升级了、插件没升级」的错位。
 *
 * metadata jar（`allMetadataJar`）也写同一路径，方便只解析 metadata 的 IDE / 工具
 * 统一按 `default/resources/...` 查找。
 *
 * ```kotlin
 * plugins { id("moe.lolosia.keel.klib") }
 *
 * keel {
 *     klibResources {
 *         resources("src/commonMain/resources")
 *     }
 * }
 * ```
 */
class KeelKlibResourcesPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        val section = KeelExtension.of(project).register(KeelKlibResourcesExtension())
        project.extensions.add("keelKlibResources", section)

        project.plugins.withId("org.jetbrains.kotlin.multiplatform") {
            project.afterEvaluate {
                if (!section.enabled || section.resources.isEmpty()) return@afterEvaluate
                val kotlin = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
                val klibTasks = kotlin.targets
                    .withType(KotlinNativeTarget::class.java)
                    .map { "${it.name}Klib" }
                    .toSet()
                project.tasks.withType(Zip::class.java).configureEach { task ->
                    if (task.name in klibTasks) addResources(project, task, section)
                }
                project.tasks.withType(Jar::class.java).configureEach { task ->
                    if (task.name == "allMetadataJar") addResources(project, task, section)
                }
            }
        }
    }

    private fun addResources(project: Project, task: Zip, section: KeelKlibResourcesExtension) {
        section.resources.forEach { source ->
            task.from(project.file(source), Action<CopySpec> { it.into(section.path) })
        }
    }
}
