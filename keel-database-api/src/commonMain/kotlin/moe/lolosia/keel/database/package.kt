package moe.lolosia.keel.database

/**
 * 取当前插件可用的数据库。
 *
 * Native 由 Host 下发的 C 能力指针构造，JVM 由 Host 注入的 JDBC 提供者构造；
 * 没有安装 database 能力时返回 null。同一个插件多次调用返回同一实例。
 */
expect fun currentDatabase(): Database?

/**
 * 当前能力包声明的方言 id（`sqlite` / `mariadb`），没有能力包时为 null。
 *
 * ORM 用它选择 `SqlDialect`；业务代码不需要直接读。
 */
expect fun currentDialect(): String?

/** 当前能力包声明的能力标签，供业务做可选降级。 */
expect fun currentFeatures(): Set<String>
