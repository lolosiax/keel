import moe.lolosia.keel.gradle.common.*
import org.gradle.api.publish.maven.MavenPublication

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    id("moe.lolosia.keel.plugin")
    // 组 / 规则走 ORM；迁移脚本按运行期方言选择
    id("moe.lolosia.keel.database")
    `maven-publish`
}

group = "moe.lolosia.keel.plugins"
version = libs.versions.keel.get()

apply(from = "../gradle/publishing.gradle.kts")

// 插件包以 .keel 工件发布，供外部插件在 requires 里声明 rbac 时自动装配
publishing {
    publications {
        create<MavenPublication>("keel") {
            artifactId = "keel-plugin-basic-rbac"
            artifact(tasks.named("keelPackageRelease")) { extension = "keel" }
        }
    }
}

// 目标 / sharedLib / keel-api 依赖 / opt-in / 数据库门面（requires: database）由插件自动补齐
keel {
    plugin {
        // JVM 调试回路通过反射加载这个类（plugin.json.mainClass）
        jvmMainClass = "moe.lolosia.keel.plugins.rbac.BasicRbacPlugin"
        // 与其它插件一致：默认三目标一起出包，Linux 部署直接用同一个 .keel
        target("mingwX64")
        target("linuxX64")
        target("linuxArm64")
        // 联调本仓库 Host 源码：本地 debug Host + 同一次构建的位置表
        localHost()
        // 开发时可用 sqlite 直接跑迁移与 ORM：KEEL_DB_URL=sqlite://keel-rbac.db
        runPlugin("moe.lolosia.keel:keel-database-sqlite:${libs.versions.keel.get()}@keel")
    }
    database {
        // 仅作为没有运行期能力包时的兜底；实际方言优先读能力包下发的值
        dialect = "mariadb"
    }
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.datetime)
        }
    }
}
