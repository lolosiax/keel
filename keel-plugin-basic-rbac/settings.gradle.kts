pluginManagement {
    includeBuild("../keel-plugin-gradle-plugin")
    includeBuild("../keel-abi-gradle-plugin")
    includeBuild("../keel-database-gradle-plugin")
    repositories {
        mavenLocal()
        maven("https://maven.aliyun.com/repository/public/")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenLocal()
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
        val repoFile = java.io.File(settingsDir, "../local.properties")
        val properties = java.util.Properties().apply {
            if (repoFile.isFile) repoFile.inputStream().use { load(it) }
        }
        val repoUrl = properties.getProperty("keel.repo").orEmpty()
        if (repoUrl.isNotBlank()) {
            maven {
                url = uri(repoUrl)
                isAllowInsecureProtocol = true
                val username = properties.getProperty("keel.username").orEmpty()
                val password = properties.getProperty("keel.password").orEmpty()
                if (username.isNotBlank() || password.isNotBlank()) {
                    credentials {
                        this.username = username
                        this.password = password
                    }
                }
            }
        }
    }
    versionCatalogs {
        create("libs") { from(files("../gradle/libs.versions.toml")) }
    }
}

rootProject.name = "keel-plugin-basic-rbac"

// 契约工件与默认实现同属一个构建。坐标是中性的 `keel-plugin-rbac-api`：
// 可替换能力由框架发布契约，谁实现 rbac 都实现这份接口。
include(":keel-plugin-rbac-api")
project(":keel-plugin-rbac-api").projectDir = file("api")
