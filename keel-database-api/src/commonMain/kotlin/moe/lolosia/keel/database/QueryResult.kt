package moe.lolosia.keel.database

/**
 * 查询结果集。
 *
 * 必须调用 [close] 释放底层资源；推荐用 `use { }`。未读完就关闭是允许的。
 */
interface QueryResult : AutoCloseable {

    /** 当前行的列数；第一次 [next] 成功后才有意义。 */
    val columns: Int

    /** 当前行；[next] 返回 false 后为 null。 */
    val row: Row?

    /**
     * 前进一行。
     *
     * @return false 表示没有更多行
     * @throws DatabaseException 驱动返回错误
     */
    fun next(): Boolean

    override fun close()
}
