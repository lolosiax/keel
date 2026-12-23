import moe.lolosia.keel.gradle.common.*
import org.gradle.api.publish.maven.MavenPublication

/**
 * 通用 WebView2 壳插件：持有唯一的 WebView2 窗口（侧边栏 + 插件页面 iframe），
 * 负责页面资源物化、外层信封转发，以及把页面 RPC 经 Host `UI_CALL` 路由到目标插件。
 */
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    id("moe.lolosia.keel.plugin")
    `maven-publish`
}

group = "moe.lolosia.keel.plugins"
version = libs.versions.keel.get()

apply(from = "../gradle/publishing.gradle.kts")

publishing {
    publications {
        create<MavenPublication>("keel") {
            artifactId = "keel-plugin-webview"
            artifact(tasks.named("keelPackageRelease")) { extension = "keel" }
        }
    }
}

keel {
    plugin {
        keelVersion = libs.versions.keel.get()
        target("mingwX64")
        buildType = "DEBUG"
        resources("build/generated/pluginResources")
    }
}

kotlin {
    mingwX64 {
        binaries.sharedLib { baseName = "keel-plugin-webview" }
        compilations.getByName("main").cinterops {
            create("keelwebview") {
                definitionFile.set(project.file("src/nativeInterop/cinterop/keel_webview.def"))
                includeDirs.allHeaders(rootProject.file("native/include"))
            }
        }
    }

    sourceSets {
        all {
            languageSettings.optIn("kotlinx.cinterop.ExperimentalForeignApi")
        }
        commonMain.dependencies {
            api("moe.lolosia.keel:keel-api:${libs.versions.keel.get()}")
            api("moe.lolosia.keel:keel-ui:${libs.versions.keel.get()}")
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
    }
}

/** 把 CMake 构建出的 WebView2 外壳 DLL 复制进插件资源 `native/`。 */
val copyNative by tasks.registering(Sync::class) {
    group = "keel"
    description = "把 WebView2 外壳 DLL 复制进插件资源目录"
    dependsOn(":native:nativeBuild")
    from(rootProject.layout.projectDirectory.dir("native/build/cmake/Release")) {
        include("keel_webview.dll", "WebView2Loader.dll")
    }
    into(layout.buildDirectory.dir("generated/pluginResources/native"))
}

tasks.matching {
    it.name == "keelPackage" || it.name == "keelPackageRelease" || it.name == "keelPrepareRun"
}.configureEach {
    dependsOn(copyNative)
}
