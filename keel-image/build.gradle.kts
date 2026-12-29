import moe.lolosia.keel.gradle.common.*

// keel-image：纯图像处理库（不依赖 keel-api）。
//
// png / jpeg / webp 通过 cinterop 把静态库嵌入 klib，消费方只加一行依赖；
// GIF 首帧解码是纯 Kotlin（LZW / 透明色 / interlace），不链 giflib。
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    id("moe.lolosia.keel.thirdparty")
    `maven-publish`
}

group = "moe.lolosia.keel"
version = libs.versions.keel.get()

apply(from = "../gradle/publishing.gradle.kts")

kotlin {
    mingwX64()
    linuxX64()
    linuxArm64()
    // JVM 调试回路：JDK ImageIO + webp-imageio（JNI 绑定 libwebp，读 / 写都支持）
    jvm()

    sourceSets {
        all {
            languageSettings.optIn("kotlinx.cinterop.ExperimentalForeignApi")
        }
        // WebP 走 JNI（自带各平台原生库，首次使用时解压到临时目录再 System.load）；
        // 纯 Java 的 ImageIO 插件只能读，缩略图编码需要写，所以选 JNI 版
        getByName("jvmMain").dependencies {
            implementation(libs.webp.imageio)
        }
        // cinterop 的结构体在 commonMain 的契约里会被降级成不透明类型，
        // 因此 native 侧实现放在目标源集；同一份 actual 通过 srcDir 被三个目标共享。
        val nativeInteropDir = "src/nativeInteropMain/kotlin"
        getByName("mingwX64Main").kotlin.srcDir(nativeInteropDir)
        getByName("linuxX64Main").kotlin.srcDir(nativeInteropDir)
        getByName("linuxArm64Main").kotlin.srcDir(nativeInteropDir)
    }
}

keel {
    thirdparty {
        // 版本来自 keel-thirdparty/manifest.json 的 `version-keel.revision`
        library("png") { version = "1.6.44-keel.1" }
        // keel 自己的 libpng 逐行降采样封装，版本跟随 libpng
        library("pngscale") { version = "1.6.44-keel.1" }
        library("jpeg") { version = "3.1.0-keel.1" }
        library("webp") { version = "1.6.0-keel.1" }
    }
}
