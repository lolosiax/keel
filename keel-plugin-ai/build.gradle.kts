import moe.lolosia.keel.gradle.common.*
import org.gradle.api.publish.maven.MavenPublication

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    id("moe.lolosia.keel.plugin")
    `maven-publish`
}

group = "moe.lolosia.keel.plugins"
version = libs.versions.keel.get()

apply(from = "../gradle/publishing.gradle.kts")

// 插件包以 .keel 工件发布，供外部插件在 requires 里声明 ai 时自动装配
publishing {
    publications {
        create<MavenPublication>("keel") {
            artifactId = "keel-plugin-ai"
            artifact(tasks.named("keelPackageRelease")) { extension = "keel" }
        }
    }
}

// 目标 / sharedLib / keel-api 依赖 / opt-in / 数据库门面（requires: database）由插件自动补齐
keel {
    plugin {
        // 当前开发机先打 mingwX64；Linux 目标在对应平台或 CI 上打
        target("mingwX64")
        // 联调本仓库 Host 源码：本地 debug Host + 同一次构建的位置表
        localHost()
    }
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.datetime)
            // 本地文件多模态输入（FileSystemMediaResource）
            implementation(libs.okio)
            // 出站 HTTP：只有 client-core 进 common，引擎按目标各取一份
            implementation(libs.ktor.client.core)
        }
        // Windows 用系统 WinHTTP；Linux 用 libcurl（K/N cinterop，需系统库）
        mingwMain.dependencies {
            implementation(libs.ktor.client.winhttp)
        }
        linuxMain.dependencies {
            implementation(libs.ktor.client.curl)
        }
    }
}
