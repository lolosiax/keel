package moe.lolosia.keel.abi.jvm

import java.sql.Connection
import kotlin.concurrent.Volatile

/**
 * Host 注册的 JDBC 连接来源。
 *
 * 这个包在插件 ClassLoader 里是 parent-first：Host 与插件的 `keel-database-api`
 * 看到的是同一个对象，因此不需要把每次 SQL 都改成跨运行时 RPC。
 */
object KeelDatabaseBridge {

    /** Host 启动时注入；没有配置数据库时为 null。 */
    @Volatile
    var provider: KeelDatabaseProvider? = null
}

/** JDBC 连接来源；由 Host 实现，插件侧只负责 SQL 与行映射。 */
interface KeelDatabaseProvider {

    /** `sqlite` / `mariadb`，供 ORM 选方言。 */
    val dialect: String

    /** 能力标签，供业务做可选降级。 */
    val features: Set<String>

    /** 取一条连接；调用方负责关闭。 */
    fun connection(): Connection
}
