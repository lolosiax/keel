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
        // JVM 调试回路通过反射加载这个类（plugin.json.mainClass）
        jvmMainClass = "moe.lolosia.keel.plugins.ai.AiPlugin"
        // 默认三目标一起出包：Linux 部署（RK3566 / x64）直接用同一个 .keel
        target("mingwX64")
        target("linuxX64")
        target("linuxArm64")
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
        // JVM 调试回路用 CIO；jvm 目标只在 -Pkeel.jvmDebug=true 时存在，
        // 用 matching 避免“source set 没有 target”的告警
        sourceSets.matching { it.name == "jvmMain" }.configureEach {
            dependencies {
                implementation(libs.ktor.client.cio)
            }
        }
    }
    // Ktor 的 curl cinterop klib 内置了未按 -fPIC 编译的静态 libcurl / nghttp2 / OpenSSL。
    // 链接 Linux 共享库时，链接器不允许对可被抢占的符号做 PC32 重定位；`-Bsymbolic`
    // 把这些引用绑定到库内定义，即可产出 .so（插件只通过 C ABI 导出入口，不受影响）。
    targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>()
        .matching { it.name.startsWith("linux") }
        .configureEach {
            binaries.withType<org.jetbrains.kotlin.gradle.plugin.mpp.SharedLibrary>()
                .configureEach { linkerOpts("-Bsymbolic") }
        }
}
