import moe.lolosia.keel.gradle.common.*

/**
 * 模板插件：实现 `TemplateUiApi`，注册生成的 Dispatcher 并做一次本地 RPC 自检；
 * 同时把 `:ui` 的 Compose wasm 产物打进 `.keel` 的 `resources/ui/`。
 */
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.keelPlugin)
}

group = "moe.lolosia.template.ui"
version = "0.1.0"

keel {
    plugin {
        keelVersion = libs.versions.keel.get()
        target("mingwX64")
        // 使用 mavenLocal 发布的 keel-host-dev 工件，保证模板可独立构建与运行
        jvmMainClass = "moe.lolosia.template.ui.plugin.TemplateUiPlugin"
        // 页面资源由 :ui 的 wasmJs 产物同步进来；未开启 executable，先以 keelRun 验证
        resources("build/generated/pluginResources")
        // keelRun 时一起加载通用 WebView 壳插件
        runPlugin("moe.lolosia.keel.plugins:keel-plugin-webview:${libs.versions.keel.get()}@keel")
    }
}

// keel-abi 静态库按 keel 版本解析；本项目自身版本 0.1.0 是插件版本
keelAbi {
    version = libs.versions.keel.get()
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":core"))
            api(libs.keel.ui)
        }
    }
}

/** 把 Compose wasm 页面复制到插件资源 `resources/ui/`。 */
val copyUi by tasks.registering(Sync::class) {
    group = "keel"
    description = "复制模板 Compose wasm 页面到插件资源目录"
    dependsOn(":ui:wasmJsBrowserDistribution")
    from(project(":ui").layout.buildDirectory.dir("dist/wasmJs/productionExecutable"))
    into(layout.buildDirectory.dir("generated/pluginResources/ui"))
}

tasks.matching {
    it.name == "keelPackage" || it.name == "keelPackageRelease" || it.name == "keelPrepareRun"
}.configureEach {
    dependsOn(copyUi)
}
