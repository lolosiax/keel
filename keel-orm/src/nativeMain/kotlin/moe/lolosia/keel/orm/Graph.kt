package moe.lolosia.keel.orm

import moe.lolosia.keel.database.DbValue
import moe.lolosia.keel.database.KeelDatabase

/** 关联批量查询的单批上限；超过后按 IN 分块。 */
private const val GRAPH_BATCH = 500

/** `Query.withChildren` / `withRef` 的实现。 */
internal object GraphLoader {

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> loadChildren(
        database: KeelDatabase,
        meta: EntityMeta<T>,
        owners: List<T>,
        property: String,
    ) {
        val assoc = meta.association(property) as? ToManyMeta<T>
            ?: error("${meta.type.simpleName} 没有 @OneToMany 关联：$property")
        val target = assoc.target
        val ids = owners.map { meta.idOf(it) }.distinct()
        if (ids.isEmpty()) return

        val rows = mutableListOf<Any>()
        ids.chunked(GRAPH_BATCH).forEach { chunk ->
            val out = SqlRender(OrmRuntime.dialectOrThrow())
            val columns = target.columns.joinToString(", ") { out.quote(it) }
            val inList = chunk.joinToString(", ") { out.bind(it) }
            var sql = "select $columns from ${out.quote(target.table)} " +
                "where ${out.quote(assoc.mappedByColumn)} in ($inList)"
            target.softDeleteColumn?.let { sql += " and ${out.quote(it)} is null" }
            database.query(sql, out.params).use { result ->
                while (result.next()) {
                    result.row?.let { rows += target.read(it) }
                }
            }
        }

        val grouped = rows.groupBy { assoc.fkOf(it) }
        owners.forEach { owner -> assoc.load(owner, grouped[meta.idOf(owner)].orEmpty()) }
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> loadRefs(
        database: KeelDatabase,
        meta: EntityMeta<T>,
        owners: List<T>,
        property: String,
    ) {
        val assoc = meta.association(property) as? ToOneMeta<T>
            ?: error("${meta.type.simpleName} 没有 @ManyToOne / @OneToOne 关联：$property")
        val target = assoc.target
        val targetMeta = target as EntityMeta<Any>
        val fks = owners.map { assoc.fkOf(it) }.filter { it != DbValue.Null }.distinct()
        if (fks.isEmpty()) return

        val found = mutableMapOf<DbValue, Any>()
        fks.chunked(GRAPH_BATCH).forEach { chunk ->
            val out = SqlRender(OrmRuntime.dialectOrThrow())
            val columns = target.columns.joinToString(", ") { out.quote(it) }
            val inList = chunk.joinToString(", ") { out.bind(it) }
            var sql = "select $columns from ${out.quote(target.table)} " +
                "where ${out.quote(target.idColumn)} in ($inList)"
            target.softDeleteColumn?.let { sql += " and ${out.quote(it)} is null" }
            database.query(sql, out.params).use { result ->
                while (result.next()) {
                    val row = result.row ?: continue
                    val value = target.read(row)
                    found[targetMeta.idOf(value)] = value
                }
            }
        }

        owners.forEach { owner ->
            val fk = assoc.fkOf(owner)
            assoc.load(owner, if (fk == DbValue.Null) null else found[fk])
        }
    }
}

/**
 * 保存整张对象图：先处理 to-one（必要时先存目标并回填 FK），再存根实体，
 * 最后按级联声明保存子集合。
 *
 * 根实体是数据库生成主键且主键未赋值时执行 insert 并回填；否则执行 update。
 * 非生成主键的新对象请用 [insertGraph]。
 */
inline fun <reified T : Any> KeelDatabase.saveGraph(value: T): T = saveGraph(metaOf<T>(), value)

fun <T : Any> KeelDatabase.saveGraph(meta: EntityMeta<T>, value: T): T {
    saveRoot(meta, value, forceInsert = false)
    return value
}

/** 强制插入根实体与整张图；适合非生成主键、主键已由业务赋值的场景。 */
inline fun <reified T : Any> KeelDatabase.insertGraph(value: T): T = insertGraph(metaOf<T>(), value)

fun <T : Any> KeelDatabase.insertGraph(meta: EntityMeta<T>, value: T): T {
    saveRoot(meta, value, forceInsert = true)
    return value
}

@Suppress("UNCHECKED_CAST")
private fun <T : Any> KeelDatabase.saveRoot(meta: EntityMeta<T>, value: T, forceInsert: Boolean) {
    // to-one 先落库并回填 FK，根实体写出去时 FK 才是最终值
    meta.associations.filterIsInstance<ToOneMeta<T>>().forEach { assoc ->
        val ref = assoc.refOf(value) ?: return@forEach
        if (assoc.cascadeInsert || assoc.cascadeUpdate) {
            saveGraph(assoc.target as EntityMeta<Any>, ref)
        }
        assoc.attach(value, (assoc.target as EntityMeta<Any>).rawIdOf(ref))
    }

    val insert = forceInsert || (meta.generatedId && meta.isNew(value))
    if (insert) {
        insert(meta, value)
        if (meta.generatedId) meta.assignId(value, lastInsertId())
    } else {
        update(meta, value)
    }

    // to-many：父主键已知，先把 FK 写进子实体再递归保存
    meta.associations.filterIsInstance<ToManyMeta<T>>().forEach { assoc ->
        if (!assoc.cascadeInsert && !assoc.cascadeUpdate) return@forEach
        val target = assoc.target as EntityMeta<Any>
        val parentId = meta.rawIdOf(value)
        assoc.childrenOf(value).forEach { child ->
            assoc.attach(child, parentId)
            saveGraph(target, child)
        }
    }
}

/**
 * 删除整张对象图：按 `cascade = DELETE` / `orphanRemoval` 处理子行，再删根。
 *
 * 根与子行是否软删除由各自的 `@SoftDelete` 决定；`orphanRemoval` 时子行物理清理。
 */
inline fun <reified T : Any> KeelDatabase.deleteGraph(value: T) = deleteGraph(metaOf<T>(), value)

@Suppress("UNCHECKED_CAST")
fun <T : Any> KeelDatabase.deleteGraph(meta: EntityMeta<T>, value: T) {
    meta.associations.filterIsInstance<ToManyMeta<T>>().forEach { assoc ->
        if (!assoc.cascadeDelete && !assoc.orphanRemoval) return@forEach
        val target = assoc.target as EntityMeta<Any>
        val children = childrenByFk(target, assoc.mappedByColumn, meta.idOf(value))
        children.forEach { child ->
            if (assoc.orphanRemoval) hardDelete(target, child) else delete(target, child)
        }
    }
    delete(meta, value)
}

/** 查子表里 FK 命中 [parentId] 的全部行（含软删除行，级联清理需要）。 */
private fun KeelDatabase.childrenByFk(
    target: EntityMeta<*>,
    fkColumn: String,
    parentId: DbValue,
): List<Any> {
    val out = SqlRender(OrmRuntime.dialectOrThrow())
    val columns = target.columns.joinToString(", ") { out.quote(it) }
    val fk = out.bind(parentId)
    val sql = "select $columns from ${out.quote(target.table)} where ${out.quote(fkColumn)} = $fk"
    val rows = mutableListOf<Any>()
    query(sql, out.params).use { result ->
        while (result.next()) {
            result.row?.let { rows += target.read(it) }
        }
    }
    return rows
}
