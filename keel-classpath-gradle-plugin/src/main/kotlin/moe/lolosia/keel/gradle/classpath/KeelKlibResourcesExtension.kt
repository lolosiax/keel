package moe.lolosia.keel.gradle.classpath

/**
 * 把资源打进 Kotlin/Native 的 klib / metadata jar 的扩展。
 *
 * klib 本身就是 zip：资源放在 `default/resources/` 下，会随 klib 一起发布，
 * 消费方（IDEA 插件、构建脚本）无需解包整个库即可按条目读取。
 */
open class KeelKlibResourcesExtension {

    var enabled: Boolean = true

    /** 参与打包的目录 / 文件；可重复调用。 */
    val resources: MutableList<Any> = mutableListOf()

    /** 资源在 klib / metadata jar 内的目录，默认 `default/resources`。 */
    var path: String = "default/resources"

    fun resources(vararg paths: Any) {
        resources.addAll(paths)
    }
}
