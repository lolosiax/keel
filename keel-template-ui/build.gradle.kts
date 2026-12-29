plugins {
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.ksp) apply false
}

// 本机未安装 Chrome / Firefox 时跳过 wasm 浏览器测试；JVM 测试照常执行。
subprojects {
    tasks.matching { it.name == "wasmJsBrowserTest" }.configureEach {
        enabled = false
    }
}
