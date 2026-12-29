package moe.lolosia.keel.orm

import kotlin.reflect.KProperty1

/**
 * 一次查询的构建作用域。
 *
 * 泛型入口 `db.query<SysUser> { ... }` 的 lambda 接收者就是它；列访问器
 * （`val QueryScope<SysUser>.userName`）由 `keel-orm-ksp` 生成在实体所在包，
 * 查询代码与实体同包时不需要额外 import。
 *
 * 谓词只在 [where] / [and] / [or] 的 lambda 里声明，值全走参数绑定；
 * 不接受字符串列名或排序表达式。
 */
class QueryScope<T : Any> internal constructor(
    val meta: EntityMeta<T>,
    internal val dialect: SqlDialect,
) {

    private val filters = mutableListOf<Expr>()
    private val groups = mutableListOf<MutableList<Expr>>()

    internal val orders = mutableListOf<OrderTerm>()
    internal var limitValue: Int? = null
    internal var offsetValue: Int? = null

    /** 是否把软删除的行也查出来；默认只看未删除的。 */
    internal var includeDeleted: Boolean = false

    /** 单列查询 / 子查询选中的列；由 [select] 设置。 */
    internal var selected: ColumnInfo? = null
        private set

    private val current: MutableList<Expr> get() = groups.lastOrNull() ?: filters

    /** 包含软删除的行；实体没有 `@SoftDelete` 列时无效果。 */
    fun withDeleted() {
        includeDeleted = true
    }

    /**
     * 只取一列：配合 `Query.findIds()` 做两段式查询，或作为子查询的投影。
     *
     * 只接受普通列，关联属性不能投影。
     */
    fun select(property: KProperty1<T, *>) {
        selected = meta.column(property.name)
            ?: error("实体 ${meta.type.simpleName} 没有列：${property.name}")
    }

    /**
     * 子查询：`orderId isIn subQuery<ShopOrder> { select(ShopOrder::id); where { ... } }`。
     *
     * 子查询只渲染「单列 + 表 + WHERE」，不继承外层排序 / 分页；软删除过滤照常生效。
     */
    fun <S : Any> subQuery(meta: EntityMeta<S>, block: QueryScope<S>.() -> Unit): SubQuery {
        val sub = QueryScope(meta, dialect).apply(block)
        val column = sub.selected ?: error("子查询必须先用 select(...) 指定一列")
        return SubQuery { out ->
            buildString {
                append("select ").append(out.quote(column.name))
                append(" from ").append(out.quote(meta.table))
                val where = sub.renderWhere(out)
                if (where.isNotEmpty()) append(" where ").append(where)
            }
        }
    }

    /** 顶层条件，多个条件之间是 AND。 */
    fun where(block: QueryScope<T>.() -> Unit) {
        apply(block)
    }

    /** 显式 AND 分组：`and { ... }`。 */
    fun and(block: QueryScope<T>.() -> Unit) = group("AND", block)

    /** 显式 OR 分组：`or { ... }`。 */
    fun or(block: QueryScope<T>.() -> Unit) = group("OR", block)

    fun orderBy(vararg terms: OrderTerm) {
        orders += terms
    }

    fun limit(value: Int): QueryScope<T> = apply { limitValue = value }

    fun offset(value: Int): QueryScope<T> = apply { offsetValue = value }

    /** 生成物用的列工厂；业务代码通过生成的扩展属性访问列。 */
    fun <V> col(name: String, type: OrmType<V>): Col<V> = Col(name, type)

    infix fun <V> Col<V>.eq(value: V) = add(CompareExpr(this, "=", value))

    infix fun <V> Col<V>.ne(value: V) = add(CompareExpr(this, "<>", value))

    infix fun <V> Col<V>.gt(value: V) = add(CompareExpr(this, ">", value))

    infix fun <V> Col<V>.ge(value: V) = add(CompareExpr(this, ">=", value))

    infix fun <V> Col<V>.lt(value: V) = add(CompareExpr(this, "<", value))

    infix fun <V> Col<V>.le(value: V) = add(CompareExpr(this, "<=", value))

    fun <V> Col<V>.isNull() = add(NullCheckExpr(this, true))

    fun <V> Col<V>.isNotNull() = add(NullCheckExpr(this, false))

    infix fun <V> Col<V>.isIn(values: Iterable<V>) = add(InExpr(this, values.toList(), false))

    infix fun <V> Col<V>.isNotIn(values: Iterable<V>) = add(InExpr(this, values.toList(), true))

    /** `in (select ...)`；子查询由 [subQuery] 构造。 */
    infix fun <V> Col<V>.isIn(subQuery: SubQuery) = add(SubQueryExpr(this, subQuery, false))

    infix fun <V> Col<V>.isNotIn(subQuery: SubQuery) = add(SubQueryExpr(this, subQuery, true))

    infix fun <V : Comparable<V>> Col<V>.between(range: ClosedRange<V>) =
        add(BetweenExpr(this, range.start, range.endInclusive))

    /** 原始 LIKE 模式；用户输入请用 [contains] / [startsWith] / [endsWith]。 */
    fun Col<String>.like(pattern: String) = add(LikeExpr(this, pattern, false))

    fun Col<String>.notLike(pattern: String) = add(LikeExpr(this, pattern, true))

    fun Col<String>.contains(text: String) = add(LikeExpr(this, "%${escapeLike(text)}%", false))

    fun Col<String>.startsWith(text: String) = add(LikeExpr(this, "${escapeLike(text)}%", false))

    fun Col<String>.endsWith(text: String) = add(LikeExpr(this, "%${escapeLike(text)}", false))

    fun <V> Col<V>.asc(): OrderTerm = OrderTerm(this, false)

    fun <V> Col<V>.desc(): OrderTerm = OrderTerm(this, true)

    private fun add(expr: Expr) {
        current += expr
    }

    private fun group(conjunction: String, block: QueryScope<T>.() -> Unit) {
        val bucket = mutableListOf<Expr>()
        groups += bucket
        try {
            apply(block)
        } finally {
            groups.removeAt(groups.lastIndex)
        }
        // 分组以当前组为父节点，所以空 lambda 也会留下恒真条件，保持 SQL 合法
        add(GroupExpr(conjunction, bucket))
    }

    internal fun renderWhere(out: SqlRender): String {
        val parts = mutableListOf<String>()
        val softColumn = meta.softDeleteColumn
        if (!includeDeleted && softColumn != null) {
            parts += "${out.quote(softColumn)} is null"
        }
        parts += filters.map { it.render(out) }
        return parts.joinToString(" AND ")
    }

    private fun escapeLike(text: String): String = text
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")
}

/** 泛型入口：`subQuery<ShopOrder> { select(ShopOrder::id); where { ... } }`。 */
inline fun <reified S : Any> QueryScope<*>.subQuery(
    noinline block: QueryScope<S>.() -> Unit,
): SubQuery = subQuery(metaOf<S>(), block)
