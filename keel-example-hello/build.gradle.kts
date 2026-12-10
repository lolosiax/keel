import moe.lolosia.keel.gradle.common.*

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    // 示例控制器里的 DTO 用 @Serializable，生成器按类型取序列化器
    alias(libs.plugins.kotlin.serialization)
    id("moe.lolosia.keel.plugin")
    // ORM 接线：挂 keel-orm-ksp、加 keel-orm / keel-database-api、下发方言
    id("moe.lolosia.keel.database")
}

group = "moe.lolosia.keel.plugins"
version = libs.versions.keel.get()

// 目标 / sharedLib / keel-api 依赖 / opt-in 由 moe.lolosia.keel.plugin 自动补齐
keel {
    plugin {
        // JVM 调试回路通过反射加载这个类（plugin.json.mainClass）
        jvmMainClass = "moe.lolosia.keel.plugins.hello.HelloPlugin"
        // 当前开发机先只打 mingwX64；Linux 目标在对应平台或 CI 上打
        target("mingwX64")
        // 联调本仓库 Host 源码：本地 debug Host + 同一次构建的位置表
        localHost()
    }
    database {
        dialect = "sqlite"
    }
}
