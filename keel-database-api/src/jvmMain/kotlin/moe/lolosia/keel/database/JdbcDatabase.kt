package moe.lolosia.keel.database

import java.math.BigDecimal
import java.sql.Clob
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import moe.lolosia.keel.abi.jvm.KeelDatabaseProvider

/** 自增主键在事务内外的共享槽位；事务实例与外层实例看到同一个值。 */
internal class LastInsertId {
    @Volatile
    var value: Long = 0
}

/**
 * JVM 调试回路的 JDBC 实现。
 *
 * 每次调用向 [provider] 取一条连接并立即归还；事务把同一条连接固定给 [pinned]。
 * 结果集在 [query] 返回前整体物化，SQLite / MariaDB 的行映射走同一套运行时类型判断。
 */
internal class JdbcDatabase(
    private val provider: KeelDatabaseProvider,
    private val pinned: Connection? = null,
    private val lastId: LastInsertId = LastInsertId(),
) : Database {

    override fun exec(sql: String, params: List<DbValue>): Long = withConnection { connection ->
        val wantsKeys = sql.trimStart().startsWith("insert", ignoreCase = true)
        val statement = if (wantsKeys) {
            connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)
        } else {
            connection.prepareStatement(sql)
        }
        statement.use {
            it.bind(params, sqlite = provider.dialect == "sqlite")
            val affected = it.executeUpdate().toLong()
            if (wantsKeys) {
                val generated = it.generatedKeys.use { keys -> if (keys.next()) keys.getLong(1) else 0L }
                lastId.value = generated.takeIf { value -> value > 0L } ?: queryLastInsertId(connection)
            }
            affected
        }
    }

    override fun query(sql: String, params: List<DbValue>): QueryResult = withConnection { connection ->
        connection.prepareStatement(sql).use { statement ->
            statement.bind(params, sqlite = provider.dialect == "sqlite")
            statement.executeQuery().use { result ->
                val columns = result.metaData.columnCount
                val rows = ArrayList<Row>()
                while (result.next()) {
                    val values = ArrayList<DbValue>(columns)
                    for (index in 1..columns) values += result.readValue(index)
                    rows += Row(values)
                }
                JdbcQueryResult(columns, rows)
            }
        }
    }

    override fun <T> transaction(block: (Database) -> T): T {
        val existing = pinned
        if (existing != null) {
            // 已在事务里：沿用当前连接，提交 / 回滚交给最外层
            return block(this)
        }
        val connection = provider.connection()
        val previousAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            val result = block(JdbcDatabase(provider, connection, lastId))
            connection.commit()
            return result
        } catch (t: Throwable) {
            runCatching { connection.rollback() }
            throw t
        } finally {
            runCatching { connection.autoCommit = previousAutoCommit }
            runCatching { connection.close() }
        }
    }

    override fun lastInsertId(): Long = lastId.value

    override fun ping() {
        val ok = withConnection { it.isValid(2) }
        if (!ok) throw DatabaseException("ping 失败：连接不可用", status = -1)
    }

    override fun poolStats(): DbPoolStats? = null

    private fun <T> withConnection(block: (Connection) -> T): T {
        val existing = pinned
        if (existing != null) return guarded { block(existing) }
        return guarded {
            provider.connection().use { connection -> block(connection) }
        }
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: SQLException) {
        throw DatabaseException("数据库调用失败：${e.message ?: e.sqlState ?: "SQL 错误"}", status = -1)
    }

    /** 驱动不支持 generated keys 时，在同一条连接上回查。 */
    private fun queryLastInsertId(connection: Connection): Long = runCatching {
        val sql = if (provider.dialect == "sqlite") "select last_insert_rowid()" else "select last_insert_id()"
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                if (result.next()) result.getLong(1) else 0L
            }
        }
    }.getOrDefault(0L)
}

private class JdbcQueryResult(
    override val columns: Int,
    private val rows: List<Row>,
) : QueryResult {

    private var index = -1

    override var row: Row? = null
        private set

    override fun next(): Boolean {
        if (index + 1 >= rows.size) {
            row = null
            return false
        }
        index++
        row = rows[index]
        return true
    }

    override fun close() {
        index = rows.size
        row = null
    }
}

private fun PreparedStatement.bind(params: List<DbValue>, sqlite: Boolean) {
    params.forEachIndexed { index, value -> bindOne(index + 1, value, sqlite) }
}

private fun PreparedStatement.bindOne(index: Int, value: DbValue, sqlite: Boolean) {
    when (value) {
        DbValue.Null -> setNull(index, Types.NULL)
        is DbValue.Text -> setString(index, value.value)
        is DbValue.Integer -> setLong(index, value.value)
        is DbValue.Float -> setDouble(index, value.value)
        // SQLite 驱动不实现 setBigDecimal，按规范文本写入
        is DbValue.Decimal ->
            if (sqlite) setString(index, value.value) else setBigDecimal(index, BigDecimal(value.value))

        // Native 的 SQLite 能力包不支持 TIMESTAMP 参数；JVM 用 epoch 微秒整数近似
        is DbValue.Timestamp ->
            if (sqlite) setLong(index, value.micros) else setTimestamp(index, timestampOf(value.micros))
        is DbValue.Json -> setString(index, value.value)
        is DbValue.Uuid -> setString(index, value.value)
        is DbValue.Bool -> setBoolean(index, value.value)
        is DbValue.Blob -> setBytes(index, value.value)
    }
}

private fun timestampOf(micros: Long): Timestamp {
    val seconds = Math.floorDiv(micros, 1_000_000L)
    val nanos = Math.floorMod(micros, 1_000_000L) * 1_000L
    return Timestamp.from(Instant.ofEpochSecond(seconds, nanos))
}

private fun ResultSet.readValue(index: Int): DbValue {
    val value = getObject(index) ?: return DbValue.Null
    return when (value) {
        is Boolean -> DbValue.Bool(value)
        is Byte, is Short, is Int, is Long -> DbValue.Integer((value as Number).toLong())
        is Float, is Double -> DbValue.Float((value as Number).toDouble())
        is BigDecimal -> DbValue.Decimal(value.toPlainString())
        is ByteArray -> DbValue.Blob(value)
        is Timestamp -> DbValue.Timestamp(value.toInstant().toMicros())
        is LocalDateTime -> DbValue.Timestamp(value.toInstant(ZoneOffset.UTC).toMicros())
        is OffsetDateTime -> DbValue.Timestamp(value.toInstant().toMicros())
        is LocalDate -> DbValue.Timestamp(value.atStartOfDay(ZoneOffset.UTC).toInstant().toMicros())
        is LocalTime -> DbValue.Timestamp(value.toSecondOfDay() * 1_000_000L)
        is java.time.Instant -> DbValue.Timestamp(value.toMicros())
        is java.util.Date -> DbValue.Timestamp(value.toInstant().toMicros())
        is String -> DbValue.Text(value)
        is Clob -> DbValue.Text(value.getSubString(1, value.length().toInt()))
        is java.sql.Blob -> DbValue.Blob(value.getBytes(1, value.length().toInt()))
        else -> DbValue.Text(value.toString())
    }
}

private fun Instant.toMicros(): Long = epochSecond * 1_000_000L + nano / 1_000L
