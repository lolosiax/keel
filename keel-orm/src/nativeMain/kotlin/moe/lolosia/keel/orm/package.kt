package moe.lolosia.keel.orm

import moe.lolosia.keel.api.web.Context
import moe.lolosia.keel.database.KeelDatabase
import moe.lolosia.keel.database.database
import kotlin.reflect.KClass
import kotlin.time.Clock

/** 泛型入口：`db.query<SysUser> { ... }`。 */
inline fun <reified T : Any> metaOf(): EntityMeta<T> = EntityMetas.of(T::class)

fun <T : Any> metaOf(type: KClass<T>): EntityMeta<T> = EntityMetas.of(type)

/**
 * 开始一条单表查询。
 *
 * ```kotlin
 * ctx.query<SysUser> {
 *     where {
 *         isUse eq true
 *         or { userName.contains(keyword); email.contains(keyword) }
 *     }
 *     orderBy(createdAt.desc())
 *     limit(20).offset(0)
 * }.findPage()
 * ```
 */
inline fun <reified T : Any> KeelDatabase.query(
    noinline block: QueryScope<T>.() -> Unit = {},
): Query<T> = query(metaOf<T>(), block)

fun <T : Any> KeelDatabase.query(
    meta: EntityMeta<T>,
    block: QueryScope<T>.() -> Unit = {},
): Query<T> = Query(this, meta, QueryScope(meta, OrmRuntime.dialectOrThrow()).apply(block))

/** 插入一行；返回受影响行数。数据库生成的主键用 [lastInsertId] 回填。 */
inline fun <reified T : Any> KeelDatabase.insert(value: T): Long = insert(metaOf<T>(), value)

fun <T : Any> KeelDatabase.insert(meta: EntityMeta<T>, value: T): Long {
    if (meta.insertColumns.isEmpty()) {
        error("实体 ${meta.type.simpleName} 没有可插入的列")
    }
    // 审计时间在写参数生成之前落到实体上，writeInsert 才能取到新值
    val now = Clock.System.now()
    meta.stampCreated(value, now)
    meta.stampModified(value, now)
    val out = SqlRender(OrmRuntime.dialectOrThrow())
    val values = meta.writeInsert(value)
    val columns = meta.insertColumns.joinToString(", ") { out.quote(it) }
    val placeholders = values.joinToString(", ") { out.bind(it) }
    return exec(
        "insert into ${out.quote(meta.table)} ($columns) values ($placeholders)",
        out.params,
    )
}

/** 单条 INSERT 承载的最大行数；给参数上限留余量（SQLite 999 / MariaDB 65535）。 */
private const val INSERT_BATCH = 500

/**
 * 批量插入；返回受影响行数。
 *
 * 所有行共用同一次审计时间，SQL 按 [INSERT_BATCH] 行分块渲染。
 * 数据库生成的主键**不会回填**：需要主键时请逐条 [insert]，或插入后按业务唯一键回查。
 */
inline fun <reified T : Any> KeelDatabase.insertAll(values: Iterable<T>): Long =
    insertAll(metaOf<T>(), values)

fun <T : Any> KeelDatabase.insertAll(meta: EntityMeta<T>, values: Iterable<T>): Long {
    val rows = values.toList()
    if (rows.isEmpty()) return 0L
    if (meta.insertColumns.isEmpty()) {
        error("实体 ${meta.type.simpleName} 没有可插入的列")
    }
    val now = Clock.System.now()
    rows.forEach {
        meta.stampCreated(it, now)
        meta.stampModified(it, now)
    }
    var affected = 0L
    rows.chunked(INSERT_BATCH).forEach { chunk ->
        val out = SqlRender(OrmRuntime.dialectOrThrow())
        val columns = meta.insertColumns.joinToString(", ") { out.quote(it) }
        val tuples = chunk.joinToString(", ") { row ->
            meta.writeInsert(row).joinToString(", ") { out.bind(it) }
        }
        affected += exec(
            "insert into ${out.quote(meta.table)} ($columns) values $tuples",
            out.params,
        )
    }
    return affected
}

/**
 * 按主键更新一行；只写本表列，不级联。
 *
 * 配置了 `@Version` 时版本加一并把它写进 WHERE；没有命中任何行时抛
 * [OptimisticLockException]。
 */
inline fun <reified T : Any> KeelDatabase.update(value: T): Long = update(metaOf<T>(), value)

fun <T : Any> KeelDatabase.update(meta: EntityMeta<T>, value: T): Long {
    if (meta.updateColumns.isEmpty()) {
        error("实体 ${meta.type.simpleName} 除主键外没有可更新的列")
    }
    val out = SqlRender(OrmRuntime.dialectOrThrow())
    meta.stampModified(value, Clock.System.now())
    val expected = meta.versionOf(value)
    meta.bumpVersion(value)
    val values = meta.writeUpdate(value)
    val assignments = meta.updateColumns.mapIndexed { index, column ->
        "${out.quote(column)} = ${out.bind(values[index])}"
    }.joinToString(", ")
    val id = meta.idOf(value)
    val idBinding = out.bind(id)
    var where = "${out.quote(meta.idColumn)} = $idBinding"
    val versionBinding = expected?.let { out.bind(it) }
    if (versionBinding != null) {
        where += " and ${out.quote(meta.versionColumn!!)} = $versionBinding"
    }
    val affected = exec(
        "update ${out.quote(meta.table)} set $assignments where $where",
        out.params,
    )
    if (versionBinding != null && affected == 0L) {
        throw OptimisticLockException(meta.table, id, expected!!)
    }
    return affected
}

/** 按主键删除；配置了 `@SoftDelete` 时只打删除时间。 */
inline fun <reified T : Any> KeelDatabase.delete(value: T): Long = delete(metaOf<T>(), value)

fun <T : Any> KeelDatabase.delete(meta: EntityMeta<T>, value: T): Long {
    val softColumn = meta.softDeleteColumn ?: return hardDelete(meta, value)
    val now = Clock.System.now()
    meta.stampModified(value, now)
    meta.markDeleted(value, now)
    val out = SqlRender(OrmRuntime.dialectOrThrow())
    val timestamp = out.bind(OrmTypes.INSTANT.encode(now))
    val id = out.bind(meta.idOf(value))
    return exec(
        "update ${out.quote(meta.table)} set ${out.quote(softColumn)} = $timestamp " +
            "where ${out.quote(meta.idColumn)} = $id",
        out.params,
    )
}

/** 物理删除一行；忽略软删除配置。 */
inline fun <reified T : Any> KeelDatabase.hardDelete(value: T): Long = hardDelete(metaOf<T>(), value)

fun <T : Any> KeelDatabase.hardDelete(meta: EntityMeta<T>, value: T): Long {
    val out = SqlRender(OrmRuntime.dialectOrThrow())
    val id = out.bind(meta.idOf(value))
    return exec(
        "delete from ${out.quote(meta.table)} where ${out.quote(meta.idColumn)} = $id",
        out.params,
    )
}

/** Web 入口：控制器继续只写 `ctx.query<SysUser> { ... }`。 */
inline fun <reified T : Any> Context.query(
    noinline block: QueryScope<T>.() -> Unit,
): Query<T> = database.query(block)

fun <T : Any> Context.query(
    meta: EntityMeta<T>,
    block: QueryScope<T>.() -> Unit,
): Query<T> = database.query(meta, block)

inline fun <reified T : Any> Context.insert(value: T): Long = database.insert(value)

inline fun <reified T : Any> Context.insertAll(values: Iterable<T>): Long = database.insertAll(values)

inline fun <reified T : Any> Context.update(value: T): Long = database.update(value)

inline fun <reified T : Any> Context.delete(value: T): Long = database.delete(value)

inline fun <reified T : Any> Context.hardDelete(value: T): Long = database.hardDelete(value)
