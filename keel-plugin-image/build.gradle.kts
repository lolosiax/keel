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

// 插件包以 .keel 工件发布；外部仓库可
// keelPlugin.runPlugin("moe.lolosia.keel.plugins:keel-plugin-image:<version>@keel") 引用
publishing {
    publications {
        create<MavenPublication>("keel") {
            artifactId = "keel-plugin-image"
            artifact(tasks.named("keelPackageRelease")) { extension = "keel" }
        }
    }
}

// 目标 / sharedLib / keel-api 依赖 / opt-in 由 moe.lolosia.keel.plugin 自动补齐
keel {
    plugin {
        // JVM 调试回路通过反射加载这个类（plugin.json.mainClass）
        jvmMainClass = "moe.lolosia.keel.plugins.image.ImagePlugin"
        // Windows 开发机直接验证；Linux 目标供生产与 CI
        target("mingwX64")
        target("linuxX64")
        target("linuxArm64")
        // 联调本仓库 Host 源码：本地 debug Host + 同一次构建的位置表
        localHost()
    }
}

kotlin {
    // ImageFs 是 expect object（Native POSIX / JVM NIO 两套实现），需要这个开关去掉 Beta 告警
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
    sourceSets {
        commonMain.dependencies {
            // 内置 codec 静态链进本插件的 dylib；消费方只依赖 api 工件，不会带上 codec
            implementation("moe.lolosia.keel:keel-image:${libs.versions.keel.get()}")
        }
    }
}
