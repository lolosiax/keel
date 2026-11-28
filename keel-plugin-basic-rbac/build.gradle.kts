import moe.lolosia.keel.gradle.common.*

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    id("moe.lolosia.keel.plugin")
}

group = "moe.lolosia.keel.plugins"
version = libs.versions.keel.get()

// 目标 / sharedLib / keel-api 依赖 / opt-in / 数据库门面（requires: database）由插件自动补齐
keel {
    plugin {
        // 与其它插件一致：开发机先打 mingwX64，Linux 目标由对应平台 / CI 打
        target("mingwX64")
        // 联调本仓库 Host 源码：本地 debug Host + 同一次构建的位置表
        localHost()
    }
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.datetime)
        }
    }
}
