import groovy.json.JsonSlurper
import moe.lolosia.keel.gradle.common.*
import org.gradle.api.publish.maven.MavenPublication
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    id("moe.lolosia.keel.plugin")
    // 用户 / 会话走 ORM；迁移脚本按运行期方言选择
    id("moe.lolosia.keel.database")
    `maven-publish`
}

group = "moe.lolosia.keel.plugins"
version = libs.versions.keel.get()

apply(from = "../gradle/publishing.gradle.kts")

// 插件包以 .keel 工件发布，供外部插件在 requires 里声明 basic-biz 时自动装配
publishing {
    publications {
        create<MavenPublication>("keel") {
            artifactId = "keel-plugin-basic-biz"
            artifact(tasks.named("keelPackageRelease")) { extension = "keel" }
        }
    }
}

// 目标 / sharedLib / keel-api 依赖 / opt-in 由 moe.lolosia.keel.plugin 自动补齐
keel {
    plugin {
        // JVM 调试回路通过反射加载这个类（plugin.json.mainClass）
        jvmMainClass = "moe.lolosia.keel.plugins.basic.biz.BasicBizPlugin"
        // 默认三目标一起出包：Linux 部署（RK3566 / x64）直接用同一个 .keel，
        // 无需再显式 `-Pkeel.targets=linuxArm64,linuxX64` 重打包
        target("mingwX64")
        target("linuxX64")
        target("linuxArm64")
        // 联调本仓库的 Host 源码：直接用本地 debug Host，并带上它的位置表
        localHost()
        // 开发时可用 sqlite 直接跑迁移与 ORM：KEEL_DB_URL=sqlite://keel-basic-biz.db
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
    // jvm 目标只在 `-Pkeel.jvmDebug=true` 时存在，用 matching 避免访问未注册的源集
    sourceSets.matching { it.name == "jvmMain" }.configureEach {
        dependencies {
            // bcrypt：Native 用 crypt_blowfish（keel-thirdparty），JVM 调试用纯 Java 实现
            implementation(libs.favre.bcrypt)
        }
    }
}

// ---------------------------------------------------------------- bcrypt（crypt_blowfish）

/**
 * bcrypt 用 `keel-thirdparty` 的 C 实现（crypt_blowfish，固定 -O2 静态编译），
 * Kotlin 侧只保留随机盐与常量时间比较。
 *
 * 仓库内开发：直接读 `../keel-thirdparty/build/dist`，并把生成侧的 stage 任务接进
 * 同一张任务图（`-Pkeel.thirdparty.dist=<dir>` 可覆盖）；单独 clone 本目录时按
 * Maven 坐标解析已发布的 zip。
 */
val thirdpartyDir = file("../keel-thirdparty")
val bcryptVersion: String = file("$thirdpartyDir/manifest.json").takeIf { it.isFile }?.let { manifest ->
    @Suppress("UNCHECKED_CAST")
    val spec = ((JsonSlurper().parse(manifest) as Map<String, Any?>)["libraries"]
        as Map<String, Map<String, Any?>>).getValue("bcrypt")
    "${spec["version"]}-keel.${(spec["revision"] as Number).toInt()}"
} ?: "1.3-keel.1"

val bcryptDist: File? = (findProperty("keel.thirdparty.dist") as String?)?.let(::file)
    ?: File(thirdpartyDir, "build/dist").takeIf { thirdpartyDir.isDirectory }

val bcryptTargets = listOf("mingwX64", "linuxArm64", "linuxX64")

bcryptTargets.forEach { targetName ->
    val cap = targetName.replaceFirstChar { it.uppercaseChar() }
    val unpackDir = layout.buildDirectory.dir("thirdparty/bcrypt/$targetName").get().asFile
    val libDir = File(unpackDir, "lib")

    val unpack = tasks.register("keelBcryptUnpack$cap") {
        group = "keel"
        description = "解出 crypt_blowfish 的头文件与 libbcrypt.a（$targetName）"
        bcryptDist?.let { inputs.dir(File(it, "bcrypt/$targetName")) }
        outputs.dir(unpackDir)
        if (gradle.includedBuilds.any { it.name == "keel-thirdparty" }) {
            dependsOn(gradle.includedBuild("keel-thirdparty").task(":stageBcrypt$cap"))
        }
        doLast {
            unpackDir.deleteRecursively()
            unpackDir.mkdirs()
            val dist = bcryptDist
            if (dist != null) {
                val source = File(dist, "bcrypt/$targetName")
                check(source.isDirectory) {
                    "keel.thirdparty.dist 里没有 bcrypt/$targetName：${source.absolutePath}"
                }
                copy { from(File(source, "include")); into(File(unpackDir, "include")) }
                copy { from(File(source, "lib")); into(libDir) }
            } else {
                // 发布 zip 的布局是 lib/<target>/libbcrypt.a，规整成 include/ + lib/
                val configuration = configurations.create("keelBcrypt$cap") {
                    isCanBeConsumed = false
                    isCanBeResolved = true
                    isTransitive = false
                }
                dependencies.add(
                    configuration.name,
                    "moe.lolosia.keel.thirdparty:bcrypt-$targetName:$bcryptVersion@zip",
                )
                copy { from(zipTree(configuration.singleFile)); into(unpackDir) }
                val nested = File(unpackDir, "lib/$targetName")
                if (nested.isDirectory) {
                    nested.listFiles().orEmpty().forEach { it.renameTo(File(libDir, it.name)) }
                    nested.deleteRecursively()
                }
            }
        }
    }

    val target = kotlin.targets.getByName(targetName) as KotlinNativeTarget
    val cinterop = target.compilations.getByName("main").cinterops.create("bcrypt")
    cinterop.definitionFile.set(file("src/nativeInterop/cinterop/bcrypt.def"))
    cinterop.includeDirs(File(unpackDir, "include"))
    // def 里用 staticLibraries = libbcrypt.a，cinterop 也要能找到库目录
    cinterop.extraOpts("-libraryPath", libDir.absolutePath)

    // cinterop 产出 klib 后链接任务才拿得到库目录；cinterop 依赖 unpack 即保证顺序
    tasks.matching { it.name == "cinteropBcrypt$cap" }.configureEach { dependsOn(unpack) }
    target.binaries.all { binary ->
        binary.linkerOpts("-L${libDir.absolutePath}")
        // `all` 在 Kotlin DSL 里按 Spec 解析，lambda 必须返回 Boolean
        true
    }
}
