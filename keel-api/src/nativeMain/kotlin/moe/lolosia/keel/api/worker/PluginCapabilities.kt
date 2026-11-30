package moe.lolosia.keel.api.worker

import kotlinx.cinterop.COpaquePointer

/**
 * Host 通过 `KeelHostApi` 下发给插件的跨运行时能力指针。
 *
 * 只允许对应的 `-api` 库读取（当前是 `keel-database-api`）；业务代码不要直接解引用，
 * 也不要把指针缓存到别的运行时。插件停用时一起清空。
 */
object PluginCapabilities {

    /** `KeelDbApi` 函数表；没有安装 database 能力包时为 null。 */
    var databaseApi: COpaquePointer? = null
        internal set

    /** database 能力实例（连接池）；与 [databaseApi] 同生命周期。 */
    var databaseHandle: COpaquePointer? = null
        internal set

    /** 能力包声明的方言 id（`sqlite` / `mariadb`）；没有能力包时为 null。 */
    var databaseDialect: String? = null
        internal set

    /** 能力包声明的能力标签；没有能力包时为空。 */
    var databaseFeatures: List<String> = emptyList()
        internal set

    /** `KeelScriptApi` 函数表（Lua）；没有安装脚本能力时为 null。 */
    var scriptLua: COpaquePointer? = null
        internal set

    /** `KeelScriptApi` 函数表（JS）；P2 恒为 null。 */
    var scriptJs: COpaquePointer? = null
        internal set
}
