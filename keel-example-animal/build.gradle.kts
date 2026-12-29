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
        jvmMainClass = "moe.lolosia.keel.plugins.animal.AnimalPlugin"
        target("mingwX64")
        // 固定产物名：另一个独立构建要按路径直接取这个包
        packageName = "keel-example-animal.keel"
        // 联调本仓库的 Host 源码：直接用本地 debug Host，并带上它的位置表
        localHost()
    }
}
