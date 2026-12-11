package moe.lolosia.keel.orm

/**
 * 一段子查询：`select 单列 from 表 where ...`。
 *
 * 只由 [QueryScope.subQuery] 构造；渲染外层语句时才展开，参数按出现顺序绑定。
 */
class SubQuery internal constructor(
    internal val renderer: (SqlRender) -> String,
)

/** `IN (子查询)` / `NOT IN (子查询)`。 */
class SubQueryExpr<T>(
    private val col: Col<T>,
    private val subQuery: SubQuery,
    private val negate: Boolean,
) : Expr {

    override fun render(out: SqlRender): String {
        val operator = if (negate) "not in" else "in"
        return "${out.quote(col.name)} $operator (${subQuery.renderer(out)})"
    }
}
