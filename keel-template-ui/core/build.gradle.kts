import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

/**
 * 插件 Native 侧与 Compose wasm 页面共享的 UI 契约 / DTO。
 *
 * `keel-ui-ksp` 会按 `@UiApi` 接口在各目标生成 `<Api>UiProxy` 与 `<Api>UiDispatcher`，
 * 两个子模块分别消费：`plugin` 用 Dispatcher，`ui` 用 Proxy。
 */
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.ksp)
}

group = "moe.lolosia.template.ui"
version = "0.1.0"

kotlin {
    jvmToolchain(21)

    jvm()
    mingwX64()
    linuxX64()
    linuxArm64()

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
    }

    sourceSets {
        commonMain.dependencies {
            api(libs.keel.ui)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:${libs.versions.kotlinx.coroutines.get()}")
        }
    }
}

// 生成物需要同时被 Native 插件与 wasmJs 页面（以及两者的 commonMain 元数据编译）看到，
// 因此只在 commonMain metadata 上跑一次，再把生成目录挂进 commonMain 源集。
val kspProcessor = "moe.lolosia.keel.toolchain:keel-ui-ksp:${libs.versions.keel.get()}"
dependencies {
    add("kspCommonMainMetadata", kspProcessor)
}

kotlin.sourceSets.getByName("commonMain").kotlin.srcDir(
    layout.buildDirectory.dir("generated/ksp/metadata/commonMain/kotlin"),
)

tasks.configureEach {
    if (name != "kspCommonMainKotlinMetadata" &&
        (name.startsWith("ksp") || name.startsWith("compileKotlin") ||
            name.startsWith("compileCommonMain") || name.startsWith("compileTestKotlin"))
    ) {
        dependsOn("kspCommonMainKotlinMetadata")
    }
}
