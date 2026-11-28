plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    // 目标集合 / 生成目录源集 / 发布配置 / 编译顺序都由插件负责
    id("moe.lolosia.keel.plugin.api")
}
