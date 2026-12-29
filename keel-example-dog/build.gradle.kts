import com.google.devtools.ksp.gradle.KspExtension
import moe.lolosia.keel.gradle.common.*

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    id("moe.lolosia.keel.plugin")
}

group = "moe.lolosia.keel.plugins"
version = libs.versions.keel.get()

// 消费方子类（Dog : Animal）的 overrides / dispatcher 由 KSP 写回源码目录
extensions.configure<KspExtension> {
    arg("keel.glue.dir", file("src/commonMain/kotlin").absolutePath)
}

// 目标 / sharedLib / keel-api 依赖 / opt-in 由 moe.lolosia.keel.plugin 自动补齐
keel {
    plugin {
        jvmMainClass = "moe.lolosia.keel.plugins.dog.DogPlugin"
        target("mingwX64")
        // 联调本仓库的 Host 源码：直接用本地 debug Host，并带上它的位置表
        localHost()
        // animal 是另一个独立构建：先构建它，把产物塞进同一个运行目录
        runPluginFile("../keel-example-animal/build/keel/keel-example-animal.keel")
    }
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            // Animal / Callable / AnimalPlugin 的镜像由声明方的 api 工件提供
            api("moe.lolosia.keel:keel-example-animal-api:${libs.versions.keel.get()}")
        }
    }
}
