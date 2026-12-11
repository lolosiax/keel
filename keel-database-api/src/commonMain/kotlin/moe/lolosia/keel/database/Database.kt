package moe.lolosia.keel.database

/**
 * 连接池指标快照。
 */
data class DbPoolStats(
    val maxConnections: Int,
    val openConnections: Int,
    val inUse: Int,
    val totalConnections: Long,
    val reconnects: Long,
    val waitTimeouts: Long,
)

/**
 * 插件侧数据库门面。
 *
 * Native 由能力包的 C 指针实现（连接池在能力包里），JVM 由 JDBC 实现；
 * 业务与 ORM 只依赖这个接口，不感知底层驱动。
 */
interface Database {

    /**
     * 执行不返回结果集的语句。
     *
     * @return 受影响行数
     * @throws DatabaseException 驱动返回错误
     */
    fun exec(sql: String, params: List<DbValue> = emptyList()): Long

    /**
     * 查询并返回结果集；调用方负责 [QueryResult.close]。
     *
     * @throws DatabaseException 驱动返回错误
     */
    fun query(sql: String, params: List<DbValue> = emptyList()): QueryResult

    /**
     * 在事务里执行 [block]：正常返回提交，抛异常回滚。
     *
     * 传给 [block] 的实例只在本次调用内可用。
     */
    fun <T> transaction(block: (Database) -> T): T

    /**
     * 最近一次写入生成的自增主键。
     *
     * 以当前线程的最近一次 `exec` 为准；连接池下不要再用
     * `select last_insert_id()` 回查，那条语句可能落到另一条连接上。
     */
    fun lastInsertId(): Long

    /**
     * 连通性检查。
     *
     * @throws DatabaseException 连接不可用
     */
    fun ping()

    /**
     * 连接池指标；驱动不提供时返回 null。
     */
    fun poolStats(): DbPoolStats?
}
