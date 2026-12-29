package moe.lolosia.keel.orm

import moe.lolosia.keel.database.DbValue

/**
 * 一个实体上的关联元数据；由 `keel-orm-ksp` 生成。
 *
 * 关联不参与 `columns` / `writeInsert`：真实值永远是本地 FK 列，
 * 这里只描述「怎么按 FK 补全对象」与「级联写图时怎么处理」。
 */
sealed class AssociationMeta<T : Any> {

    abstract val property: String

    abstract val target: EntityMeta<*>
}

/**
 * 一对多（父 → 子集合）。
 *
 * [mappedByColumn] 是子表里指向父主键的物理列；[fkOf] 从子实体取该列的值。
 */
class ToManyMeta<T : Any>(
    override val property: String,
    override val target: EntityMeta<*>,
    val mappedByColumn: String,
    val orphanRemoval: Boolean,
    val cascadeInsert: Boolean,
    val cascadeUpdate: Boolean,
    val cascadeDelete: Boolean,
    private val accessor: (T) -> MutableList<*>,
    private val replace: (T, List<Any>) -> Unit,
    /** 把父主键写回子实体的 FK 属性：`(child, parentId)`。 */
    val attach: (Any, Any) -> Unit,
    val fkOf: (Any) -> DbValue,
) : AssociationMeta<T>() {

    fun childrenOf(owner: T): List<Any> = accessor(owner).toList().filterNotNull()

    fun load(owner: T, values: List<Any>) {
        replace(owner, values)
    }
}

/**
 * 多对一 / 一对一（子 → 父对象）。
 *
 * [fkOf] 取本表 FK 列的值；[setFk] 在保存目标实体后把它的主键写回 FK 列。
 */
class ToOneMeta<T : Any>(
    override val property: String,
    override val target: EntityMeta<*>,
    val cascadeInsert: Boolean,
    val cascadeUpdate: Boolean,
    val cascadeDelete: Boolean,
    val fkOf: (T) -> DbValue,
    private val accessor: (T) -> Any?,
    private val replace: (T, Any?) -> Unit,
    private val setFk: (T, Any) -> Unit,
) : AssociationMeta<T>() {

    fun refOf(owner: T): Any? = accessor(owner)

    fun load(owner: T, value: Any?) {
        replace(owner, value)
    }

    fun attach(owner: T, id: Any) {
        setFk(owner, id)
    }
}
