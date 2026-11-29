package moe.lolosia.keel.orm

import moe.lolosia.keel.database.KeelDatabase

/**
 * 一条尚未执行的单表查询。
 *
 * 执行时统一渲染「显式列清单 + 表名 + WHERE + ORDER BY + LIMIT/OFFSET」；
 * 结果按 [EntityMeta.columns] 的位置映射成实体。ORM 保持同步，直接在插件 Worker 上调用。
 */
class Query<T : Any> internal constructor(
    internal val database: KeelDatabase,
    internal val meta: EntityMeta<T>,
    private val scope: QueryScope<T>,
) {

    private val includeChildren = mutableListOf<String>()
    private val includeRefs = mutableListOf<String>()

    /** 批量补全一对多集合：`withChildren(ShopOrder::items)`。 */
    fun withChildren(vararg properties: kotlin.reflect.KProperty1<T, *>): Query<T> = apply {
        properties.forEach { includeChildren += it.name }
    }

    /** 批量补全多对一 / 一对一对象：`withRef(ShopOrder::category)`。 */
    fun withRef(vararg properties: kotlin.reflect.KProperty1<T, *>): Query<T> = apply {
        properties.forEach { includeRefs += it.name }
    }

    fun findList(): List<T> = fetch(scope.limitValue, scope.offsetValue).also { applyIncludes(it) }

    fun findFirst(): T? = fetch(1, null).also { applyIncludes(it) }.firstOrNull()

    /**
     * 只取 [QueryScope.select] 指定的那一列，适合两段式查询（先取 id，再按 id 查明细）。
     *
     * 列类型由调用方决定：`val ids: List<Long> = ...findIds()`。
     * 集合关联（`withChildren` / `withRef`）在单列查询下不可用。
     */
    @Suppress("UNCHECKED_CAST")
    fun <V> findIds(): List<V> {
        val column = scope.selected ?: error("findIds 需要先在查询里 select(...) 指定一列")
        val type = column.type as OrmType<V>
        val out = SqlRender(scope.dialect)
        val sql = buildSelect(out, scope.limitValue, scope.offsetValue)
        return database.query(sql, out.params).use { result ->
            val list = ArrayList<V>()
            while (result.next()) {
                val row = result.row ?: continue
                list += type.decode(row, 0)
            }
            list
        }
    }

    /**
     * 惰性逐行读取，遍历结束或异常时自动关闭结果集。
     *
     * 提前 `break` 不会关闭结果集；中途放弃请改用 [findEach]。
     * 关联补全需要整页数据，因此 `withChildren` / `withRef` 不参与流式读取。
     * 能力包通常已在内部物化结果集，这里减少的是插件侧的列表分配。
     */
    fun findSequence(): Sequence<T> = sequence {
        check(scope.selected == null) { "已 select 单列，请改用 findIds()" }
        val out = SqlRender(scope.dialect)
        val sql = buildSelect(out, scope.limitValue, scope.offsetValue)
        val result = database.query(sql, out.params)
        try {
            while (result.next()) {
                val row = result.row ?: continue
                yield(meta.read(row))
            }
        } finally {
            result.close()
        }
    }

    /** 逐行回调；无论正常结束还是抛异常都会关闭结果集，适合边读边处理。 */
    fun findEach(action: (T) -> Unit) {
        check(scope.selected == null) { "已 select 单列，请改用 findIds()" }
        val out = SqlRender(scope.dialect)
        val sql = buildSelect(out, scope.limitValue, scope.offsetValue)
        database.query(sql, out.params).use { result ->
            while (result.next()) {
                val row = result.row ?: continue
                action(meta.read(row))
            }
        }
    }

    /** 符合 WHERE 的总行数，不受 LIMIT / OFFSET 影响。 */
    fun findCount(): Long {
        val out = SqlRender(scope.dialect)
        val where = scope.renderWhere(out)
        val sql = buildString {
            append("select count(*) from ").append(out.quote(meta.table))
            if (where.isNotEmpty()) append(" where ").append(where)
        }
        return database.query(sql, out.params).use { result ->
            if (!result.next()) error("count 查询没有返回行")
            result.row?.longOrNull(0) ?: 0L
        }
    }

    /** 先取 total，再取当前页；两次查询之间不做快照隔离。 */
    fun findPage(): Page<T> {
        val total = findCount()
        val items = findList()
        return Page(
            items = items,
            total = total,
            limit = scope.limitValue,
            offset = scope.offsetValue ?: 0,
        )
    }

    private fun fetch(limit: Int?, offset: Int?): List<T> {
        check(scope.selected == null) { "已 select 单列，请改用 findIds() 或 findSequence()" }
        val out = SqlRender(scope.dialect)
        val sql = buildSelect(out, limit, offset)
        return database.query(sql, out.params).use { result ->
            val list = ArrayList<T>()
            while (result.next()) {
                val row = result.row ?: continue
                list += meta.read(row)
            }
            list
        }
    }

    /** 按声明顺序补全关联；固定 1 + N 次查询，N 是关联数量。 */
    private fun applyIncludes(values: List<T>) {
        if (values.isEmpty()) return
        includeRefs.forEach { GraphLoader.loadRefs(database, meta, values, it) }
        includeChildren.forEach { GraphLoader.loadChildren(database, meta, values, it) }
    }

    private fun buildSelect(out: SqlRender, limit: Int?, offset: Int?): String = buildString {
        append("select ")
        val column = scope.selected
        if (column != null) {
            append(out.quote(column.name))
        } else {
            append(meta.columns.joinToString(", ") { out.quote(it) })
        }
        append(" from ").append(out.quote(meta.table))

        val where = scope.renderWhere(out)
        if (where.isNotEmpty()) append(" where ").append(where)

        if (scope.orders.isNotEmpty()) {
            append(" order by ")
            append(scope.orders.joinToString(", ") { it.render(out) })
        }

        when {
            limit != null -> {
                append(" limit ").append(limit)
                if (offset != null) append(" offset ").append(offset)
            }
            // 单独 OFFSET 在 SQLite / MariaDB 里都要求带 LIMIT
            offset != null -> append(" limit 9223372036854775807 offset ").append(offset)
        }
    }
}
