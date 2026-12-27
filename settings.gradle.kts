pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/public/")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        // 阿里云镜像对部分 KMP / Native 产物的同步不全，命中不到时回退 mavenCentral
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
    }
}

rootProject.name = "keel"

// 每个顶层 `keel-*` 目录都是独立的 Gradle 构建，由根构建以 composite build 的方式聚合。
// 单独构建某个部分时：gradlew -p <目录> <任务>
//
// `keel-thirdparty` 是第三方原生库的生成侧（Windows 编译 + 打包发布），
// 编译耗时长且依赖 konan 交叉工具链，默认不参与 buildAll：
//   gradlew -p keel-thirdparty compileAll / stageAll / publishAll
includeBuild("keel-gradle-common")
includeBuild("keel-classpath-gradle-plugin")
includeBuild("keel-thirdparty-gradle-plugin")
includeBuild("keel-abi-gradle-plugin")
includeBuild("keel-logger-gradle-plugin")
includeBuild("keel-logger-compiler-plugin")
includeBuild("keel-plugin-gradle-plugin")
includeBuild("keel-publish-gradle-plugin")
includeBuild("keel-database-gradle-plugin")
includeBuild("keel-router-ksp")
includeBuild("keel-plugin-ksp")
includeBuild("keel-ai-ksp")
includeBuild("keel-orm-ksp")
includeBuild("keel-classpath")
includeBuild("keel-image")
includeBuild("keel-abi")
// Host ↔ 插件在 JVM 调试回路里的唯一跨 ClassLoader ABI（见 doc/jvm-debug-runtime-design.md）
includeBuild("keel-abi-jvm")
includeBuild("keel-classpath-full")
// keel-ui / keel-ui-ksp / keel-plugin-webview 已迁入 keel-xr 仓库；本仓库从 Maven 消费其工件
// （moe.lolosia.keel:keel-ui、moe.lolosia.keel.toolchain:keel-ui-ksp、moe.lolosia.keel.plugins:keel-plugin-webview）
includeBuild("keel-api")
includeBuild("keel-database-api")
includeBuild("keel-orm")
includeBuild("keel-host")
includeBuild("keel-launcher")
includeBuild("keel-example-hello")
includeBuild("keel-example-animal")
includeBuild("keel-example-dog")
includeBuild("keel-plugin-console")
includeBuild("keel-plugin-basic-biz")
includeBuild("keel-plugin-basic-rbac")
includeBuild("keel-plugin-image")
includeBuild("keel-plugin-ai")
includeBuild("keel-database-mariadb")
includeBuild("keel-database-sqlite")
includeBuild("keel-plugin-lua")
// UI 配置测试模板（core / ui / plugin 子工程）
includeBuild("keel-template-ui")
// IDEA 插件依赖 IntelliJ 平台，默认不参与 buildAll（见根 build.gradle.kts）
includeBuild("keel-idea-plugin")
