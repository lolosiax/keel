import moe.lolosia.keel.gradle.common.*

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    id("moe.lolosia.keel.plugin")
}

group = "moe.lolosia.keel.plugins"
version = libs.versions.keel.get()

// 目标 / sharedLib / keel-api 依赖 / opt-in 由 moe.lolosia.keel.plugin 自动补齐
keel {
    plugin {
        // 当前开发机先只打 mingwX64；Linux 目标在对应平台或 CI 上打
        target("mingwX64")
        // 联调本仓库 Host 源码：本地 debug Host + 同一次构建的位置表
        localHost()
    }
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            // 内置 codec 静态链进本插件的 dylib；消费方只依赖 api 工件，不会带上 codec
            implementation("moe.lolosia.keel:keel-image:${libs.versions.keel.get()}")
        }
    }
}
