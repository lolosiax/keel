package moe.lolosia.keel.plugins.ai.db

import moe.lolosia.keel.api.web.ApiException
import moe.lolosia.keel.database.*

/**
 * 取当前插件的数据库；没有安装 database 能力包时按 503 处理。
 */
internal fun database(): KeelDatabase =
    currentDatabase() ?: throw ApiException(503, "数据库不可用：请安装 database 能力包")

/** 查询并逐行映射；结果集由本函数负责关闭。 */
internal fun <T> select(sql: String, params: List<DbValue> = emptyList(), mapper: (Row) -> T): List<T> =
    database().query(sql, params).use { result ->
        val rows = ArrayList<T>()
        while (result.next()) {
            rows += mapper(result.row ?: throw IllegalStateException("结果集返回了空行"))
        }
        rows
    }

/** 查询单行；没有结果返回 null。 */
internal fun <T> selectOne(sql: String, params: List<DbValue> = emptyList(), mapper: (Row) -> T): T? =
    select(sql, params, mapper).firstOrNull()

/** 执行写语句，返回受影响行数。 */
internal fun execute(sql: String, params: List<DbValue> = emptyList()): Long = database().exec(sql, params)

internal fun textParam(value: String): DbValue = DbValue.Text(value)

internal fun longParam(value: Long): DbValue = DbValue.Integer(value)
