pluginManagement {
    // 第三方原生库的消费接线插件在本仓库内以 composite 提供
    includeBuild("../keel-gradle-common")
    includeBuild("../keel-thirdparty-gradle-plugin")
    repositories {
        maven("https://maven.aliyun.com/repository/public/")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        // codec 的 include/ + .a 工件（png / jpeg）由 keel-thirdparty 发布；
        // 首次开发前：gradlew -p keel-thirdparty publishAll
        mavenLocal()
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
    }
    versionCatalogs {
        create("libs") { from(files("../gradle/libs.versions.toml")) }
    }
}

rootProject.name = "keel-image"
