package moe.lolosia.keel.orm

import moe.lolosia.keel.database.DbValue
import moe.lolosia.keel.database.Row
import kotlin.reflect.KClass
import kotlin.time.Instant

/**
 * 一个可查询列的描述：物理列名与 ORM 类型。
 *
 * 由生成的 meta 通过 [EntityMeta.column] 返回，供单列查询与子查询使用；
 * 业务代码不要自己构造。
 */
class ColumnInfo(val name: String, val type: OrmType<*>)

/**
 * 一个实体的运行时元数据，由 `keel-orm-ksp` 为每个 `@Table` 类生成。
 *
 * 列顺序是结果集按位置映射的唯一依据：`columns` 与 `read(row)` 的下标一一对应，
 * 生成的 SQL 永远显式列清单，不使用 `SELECT *`。
 *
 * 审计 / 版本 / 软删除是可选能力：没有对应注解时下面的默认实现返回 null / false，
 * 运行时据此跳过相关 SQL 片段。
 */
interface EntityMeta<T : Any> {

    val type: KClass<T>

    /** 物理表名。 */
    val table: String

    /** 全部列（物理名，未加引号），顺序与 [read] 的下标一致。 */
    val columns: List<String>

    /** `insert` 写入的列；数据库生成的列不在其中。 */
    val insertColumns: List<String>

    /** `update` 写入的列；主键不在其中。 */
    val updateColumns: List<String>

    /** 主键列物理名。 */
    val idColumn: String

    /** 主键是否由数据库生成。 */
    val generatedId: Boolean

    /** 无参构造：实体约定要求字段都有默认值、主键用 `lateinit`。 */
    fun new(): T

    /** 按 [columns] 的位置从结果行读出一个实体。 */
    fun read(row: Row): T

    /** 与 [insertColumns] 对齐的写参数。 */
    fun writeInsert(value: T): List<DbValue>

    /** 与 [updateColumns] 对齐的写参数。 */
    fun writeUpdate(value: T): List<DbValue>

    /** 主键值，用于 `update` / `delete` 的 WHERE。 */
    fun idOf(value: T): DbValue

    /** `@WhenCreated` 列的物理名；没有注解时为 null。 */
    val createdColumn: String? get() = null

    /** `@WhenModified` 列的物理名；没有注解时为 null。 */
    val modifiedColumn: String? get() = null

    /** `@Version` 列的物理名；没有注解时为 null。 */
    val versionColumn: String? get() = null

    /** `@SoftDelete` 列的物理名；没有注解时为 null。 */
    val softDeleteColumn: String? get() = null

    /** 本实体的全部关联；没有关联时为空。 */
    val associations: List<AssociationMeta<T>> get() = emptyList()

    /** 按属性名找关联。 */
    fun association(property: String): AssociationMeta<T>? =
        associations.firstOrNull { it.property == property }

    /** 主键的原始 Kotlin 值（不是 [DbValue]），用于回填 FK。 */
    fun rawIdOf(value: T): Any =
        error("实体 ${type.simpleName} 的 meta 未生成 rawIdOf；请重新编译插件")

    /** 主键是否还没赋值（仅对数据库生成主键有意义）。 */
    fun isNew(value: T): Boolean = false

    /**
     * 主键是否已赋值；非生成主键恒为 true。
     *
     * 生成的扩展 `实体.hasId()` 只是它的语法糖，便于业务在保存前判断。
     */
    fun hasId(value: T): Boolean = true

    /** 按属性名查列；单列查询 / 子查询用，属性不是普通列时返回 null。 */
    fun column(property: String): ColumnInfo? = null

    /** 回填数据库生成的主键；没有生成主键时是空操作。 */
    fun assignId(value: T, id: Long) {}

    /** 写入创建时间；没有 `@WhenCreated` 列时返回 false。 */
    fun stampCreated(value: T, now: Instant): Boolean = false

    /** 写入修改时间；没有 `@WhenModified` 列时返回 false。 */
    fun stampModified(value: T, now: Instant): Boolean = false

    /** 当前版本值；没有 `@Version` 列时返回 null。 */
    fun versionOf(value: T): DbValue? = null

    /** 版本加一；没有 `@Version` 列时返回 false。 */
    fun bumpVersion(value: T): Boolean = false

    /** 写入软删除时间；没有 `@SoftDelete` 列时返回 false。 */
    fun markDeleted(value: T, now: Instant): Boolean = false
}

/** 乐观锁冲突：`update` 的版本条件没有命中任何行。 */
class OptimisticLockException(
    val table: String,
    val id: DbValue,
    val version: DbValue,
) : RuntimeException("更新 $table 时版本冲突：id=$id version=$version")

