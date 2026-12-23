import moe.lolosia.keel.gradle.common.*

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    // keel-api 本身就是 api 工件：CONTRACT_FIRST 下由 KSP 生成 proxy / Key
    alias(libs.plugins.ksp)
    // 本模块自己也要被日志插件处理：`Log.site()` 在 keel-api 内部才有调用点
    id("moe.lolosia.keel.logger")
    // plugin.json 的 JSON Schema 随 klib / metadata jar 发布，消费方按版本读取
    id("moe.lolosia.keel.klib")
    `maven-publish`
}

/**
 * 只做日志改写（为了 `Log.site()`），不做调试插桩：
 *
 * - `Debug` 自己的检查点若被插进去会自递归；
 * - api 的 `locationId` 属于 api 自己的位置表，而运行期是按「上报模块」的表解析的，
 *   跨 image（同一个 keel-api 被 Host 和每个插件各链一份）解析不到。
 *
 * 桥接层需要的帧改用 `Debug.enterBridge(Log.site())` 记「命名帧」：名字 / 文件 / 行随帧自带。
 */
keel {
    logger {
        debug = false
        // 类型展开实现要生成：keel-api 的模型（插件清单、日志记录等）在调试器里也要能展开
        debugValues = true
        exceptionTrace = false
    }
    // Schema 真源放在 commonMain 资源里；klib 是 zip，打包时写进 default/resources/，
    // 这样 IDEA 插件能按工程实际依赖的 keel-api 版本读取，而不是用插件自带的旧副本。
    klibResources {
        resources("src/commonMain/resources")
    }
}

group = "moe.lolosia.keel"
version = libs.versions.keel.get()

apply(from = "../gradle/publishing.gradle.kts")

/**
 * core / contract-first 模式的 KSP 处理器。
 *
 * 本模块没有 `@KeelPluginMain`，处理器只按 `@PublicApi` 契约生成 proxy / Key；
 * 产物写到构建目录（不入库），编译前由 KSP 重新生成。
 */
ksp {
    arg("keel.api.mode", "CONTRACT_FIRST")
    arg("keel.api.dir", layout.buildDirectory.dir("generated/keel/api").get().asFile.absolutePath)
    // 提供者侧分发器落在 native 构建目录：RequestContextImpl 是跨 target 共享的实现
    arg("keel.provider.dir", layout.buildDirectory.dir("generated/keel/provider").get().asFile.absolutePath)
}

// 处理器依赖必须赶在 KSP 建 `ksp<target>` 配置时挂上（KSP 在 afterEvaluate 里固定 classpath）
configurations.configureEach {
    if (name == "kspMingwX64" || name == "kspLinuxArm64" || name == "kspLinuxX64") {
        project.dependencies.add(
            name,
            "moe.lolosia.keel.toolchain:keel-plugin-ksp:${libs.versions.keel.get()}",
        )
    }
}

// ABI 头文件归 keel-abi 所有（契约与实现同属一个构建）；def 仍留在本构建。
// 当前直接读兄弟目录的头文件；等 keel-abi 发布 include 产物后改为构建期解压。
val abiIncludeDir = file("../keel-abi/src/nativeCpp")
val abiDef = file("src/nativeInterop/cinterop/keelabi.def")

kotlin {
    // 仅用于本地调试回路（见 doc/jvm-debug-runtime-design.md），不进入 Native 发布真源
    jvm()
    mingwX64 {
        compilations.getByName("main").cinterops.create("keelabi") {
            defFile = abiDef
            includeDirs(abiIncludeDir)
        }
    }
    linuxArm64 {
        compilations.getByName("main").cinterops.create("keelabi") {
            defFile = abiDef
            includeDirs(abiIncludeDir)
        }
    }
    linuxX64 {
        compilations.getByName("main").cinterops.create("keelabi") {
            defFile = abiDef
            includeDirs(abiIncludeDir)
        }
    }

    sourceSets {
        all {
            languageSettings.optIn("kotlinx.cinterop.ExperimentalForeignApi")
        }
        commonMain {
            // contract-first 的 proxy / Key 由 KSP 写到构建目录
            kotlin.srcDir(layout.buildDirectory.dir("generated/keel/api"))
        }
        nativeMain {
            // 提供者侧 dispatcher / 注册由 KSP 写到构建目录
            kotlin.srcDir(layout.buildDirectory.dir("generated/keel/provider"))
        }
        jvmMain.dependencies {
            // Host ↔ 插件的唯一跨 ClassLoader ABI（parent-first）
            implementation("moe.lolosia.keel:keel-abi-jvm:${libs.versions.keel.get()}")
        }
        commonMain.dependencies {
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.core)
            // 生成的服务客户端用 CBOR 编解码参数 / 返回值
            api(libs.kotlinx.serialization.cbor)
            // 控制器返回值 / 请求体按 JSON 编解码
            api(libs.kotlinx.serialization.json)
            // ctx.classpath / server.classpath 的类型来自独立 classpath 库
            api("moe.lolosia.keel:keel-classpath:${libs.versions.keel.get()}")
            // UI 页面描述 / RPC 协议与 handler 类型（wasmJs 与 Native 共用）
            api("moe.lolosia.keel:keel-ui:${libs.versions.keel.get()}")
        }
    }
}
