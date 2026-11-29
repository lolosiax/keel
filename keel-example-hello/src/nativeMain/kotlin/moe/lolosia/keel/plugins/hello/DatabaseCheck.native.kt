package moe.lolosia.keel.plugins.hello

import moe.lolosia.keel.api.Log
import moe.lolosia.keel.database.DbValue
import moe.lolosia.keel.database.KeelDatabase
import moe.lolosia.keel.database.currentDatabase
import moe.lolosia.keel.database.currentDialect
import moe.lolosia.keel.orm.Decimal
import moe.lolosia.keel.orm.delete
import moe.lolosia.keel.orm.deleteGraph
import moe.lolosia.keel.orm.insert
import moe.lolosia.keel.orm.insertAll
import moe.lolosia.keel.orm.query
import moe.lolosia.keel.orm.saveGraph
import moe.lolosia.keel.orm.subQuery
import moe.lolosia.keel.orm.update
import kotlin.time.Instant

/**
 * 数据库能力自检：`select 1` 验证链路，其余步骤验证 exec / query / 参数绑定 /
 * NULL / BLOB / Unicode / 事务回滚，以及 ORM 的 CRUD / 条件 / 排序 / 分页 / 事务。
 *
 * 没装 database 能力包时只打印一行提示，不影响插件启用；任何一步失败只告警，
 * 让 Host 与其它自检继续跑。
 */
internal actual fun checkDatabase() {
    val database = currentDatabase()
    if (database == null) {
        Log.info("database: 未安装 database 能力包")
        return
    }
    try {
        conformance(database)
    } catch (e: Exception) {
        Log.warn("database: conformance 失败：${e.message}")
        return
    }
    try {
        ormConformance(database)
    } catch (e: Exception) {
        Log.warn("orm: conformance 失败：${e.message}")
    }
}

private fun conformance(database: KeelDatabase) {
    val dialect = currentDialect()
    val ping = database.query("select 1").use { result ->
        if (!result.next()) error("select 1 没有返回行")
        result.row?.long(0)
    }

    database.exec("drop table if exists keel_check")
    database.exec(
        if (dialect == "mariadb") {
            "create table keel_check(" +
                "id bigint auto_increment primary key, name text, score double, " +
                "flag tinyint, data blob)"
        } else {
            "create table keel_check(" +
                "id integer primary key, name text, score real, flag integer, data blob)"
        }
    )
    val inserted = database.exec(
        "insert into keel_check(name, score, flag, data) values (?, ?, ?, ?)",
        listOf(
            DbValue.Text("中文🙂"),
            DbValue.Float(1.5),
            DbValue.Bool(true),
            DbValue.Blob(byteArrayOf(1, 2, 3)),
        ),
    )
    val rowId = database.lastInsertId()

    val read = database.query("select name, score, flag, data from keel_check where id = ?", listOf(DbValue.Integer(rowId)))
        .use { result ->
            if (!result.next()) error("按 id 查询没有返回行")
            val row = result.row ?: error("结果行缺失")
            Triple(row.text(0), (row[1] as? DbValue.Float)?.value, row.bytes(3))
        }

    database.exec(
        "insert into keel_check(name, score, flag, data) values (?, ?, ?, ?)",
        listOf(DbValue.Null, DbValue.Float(0.0), DbValue.Bool(false), DbValue.Null),
    )
    val nullName = database.query("select name from keel_check where name is null").use { result ->
        if (!result.next()) error("NULL 行没有返回")
        result.row?.text(0)
    }

    val before = count(database)
    runCatching {
        database.transaction { tx ->
            tx.exec("insert into keel_check(name) values ('rollback')")
            error("intentional rollback")
        }
    }
    val after = count(database)

    val journal = if (dialect == "mariadb") {
        "-"
    } else {
        database.query("pragma journal_mode").use { result ->
            if (!result.next()) error("journal_mode 没有返回行")
            result.row?.text(0) ?: "?"
        }
    }
    Log.info(
        "database[$dialect]: select 1 -> $ping, insert -> $inserted, id=$rowId, " +
            "read=${read.first}/${read.second}/${read.third?.size}, null=${nullName == null}, " +
            "rollback=${before}->$after, journal=$journal",
    )
}

private fun count(database: KeelDatabase): Long =
    database.query("select count(*) from keel_check").use { result ->
        if (!result.next()) error("count 没有返回行")
        result.row?.long(0) ?: 0L
    }

/**
 * ORM 垂直切片：建表（DDL 不交给 ORM）→ 插入 → 条件 / OR 分组 / 排序 / 分页 →
 * 更新为 NULL → 删除 → 事务回滚。
 */
private fun ormConformance(database: KeelDatabase) {
    val dialect = currentDialect()
    database.exec("drop table if exists hell_user")
    database.exec(
        if (dialect == "mariadb") {
            "create table hell_user(" +
                "id bigint auto_increment primary key, user_name varchar(255) not null, email text, " +
                "is_use tinyint not null default 1, score text, created_at bigint, " +
                "updated_at bigint, version bigint not null default 0, deleted_at bigint)"
        } else {
            "create table hell_user(" +
                "id integer primary key autoincrement, user_name text not null, email text, " +
                "is_use integer not null default 1, score text, created_at integer, " +
                "updated_at integer, version integer not null default 0, deleted_at integer)"
        }
    )

    val alice = HellUser().apply {
        userName = "alice"
        email = "alice@example.com"
        score = Decimal.of("12.34")
        createdAt = Instant.fromEpochMilliseconds(1_700_000_000_000)
    }
    database.insert(alice)
    alice.id = database.lastInsertId()

    val bob = HellUser().apply {
        userName = "bob"
        isUse = false
    }
    database.insert(bob)
    bob.id = database.lastInsertId()

    val found = database.query<HellUser> {
        where { userName eq "alice" }
    }.findFirst()

    val page = database.query<HellUser> {
        orderBy(userName.desc())
        limit(1).offset(1)
    }.findPage()
    val total = database.query<HellUser> { }.findCount()

    val filtered = database.query<HellUser> {
        where {
            isUse eq true
            or {
                userName.contains("ali")
                email.contains("example")
            }
        }
    }.findList()

    val nullEmails = database.query<HellUser> {
        where { email.isNull() }
    }.findList()

    alice.email = null
    database.update(alice)
    val updatedNull = database.query<HellUser> {
        where {
            email.isNull()
            userName eq "alice"
        }
    }.findCount()

    val deleted = database.delete(bob)
    val afterDelete = database.query<HellUser> { }.findCount()
    val withDeleted = database.query<HellUser> { withDeleted() }.findCount()
    val softDeleted = database.query<HellUser> {
        withDeleted()
        where { deletedAt.isNotNull() }
    }.findCount()

    runCatching {
        database.transaction { tx ->
            tx.insert(HellUser().apply { userName = "rollback" })
            error("intentional rollback")
        }
    }
    val afterRollback = database.query<HellUser> { }.findCount()

    // 关联图：saveGraph 回填父主键 → withChildren / withRef 批量补全 → deleteGraph 级联清理
    database.exec("drop table if exists hell_order_item")
    database.exec("drop table if exists hell_order")
    database.exec(
        if (dialect == "mariadb") {
            "create table hell_order(id bigint auto_increment primary key, user_id bigint, title varchar(255) not null)"
        } else {
            "create table hell_order(id integer primary key autoincrement, user_id integer, title text not null)"
        }
    )
    database.exec(
        if (dialect == "mariadb") {
            "create table hell_order_item(id bigint auto_increment primary key, order_id bigint, name varchar(255) not null)"
        } else {
            "create table hell_order_item(id integer primary key autoincrement, order_id integer, name text not null)"
        }
    )

    val order = HellOrder().apply {
        title = "graph"
        user = alice
        items = mutableListOf(
            HellOrderItem().apply { name = "a" },
            HellOrderItem().apply { name = "b" },
        )
    }
    database.saveGraph(order)
    val loadedOrder = database.query<HellOrder> {
        where { title eq "graph" }
    }.withChildren(HellOrder::items).withRef(HellOrder::user).findFirst()
    val graphItems = loadedOrder?.items?.size ?: 0
    val graphRef = loadedOrder?.user?.userName
    val itemRows = database.query<HellOrderItem> { }.findCount()
    database.deleteGraph(order)
    val itemsAfterGraphDelete = database.query<HellOrderItem> { }.findCount()

    // 批量插入 / 单列查询 / 子查询 / 流式读取 / hasId
    val hasIdBefore = HellUser().hasId()
    val batch = listOf(
        HellUser().apply { userName = "batch-1" },
        HellUser().apply { userName = "batch-2" },
    )
    val batchRows = database.insertAll(batch)
    val batchIds: List<Long> = database.query<HellUser> {
        where { userName.startsWith("batch-") }
        orderBy(userName.asc())
        select(HellUser::id)
    }.findIds()
    val byIds = database.query<HellUser> {
        where { id isIn batchIds }
    }.findCount()
    val bySubQuery = database.query<HellUser> {
        where {
            id isIn subQuery<HellUser> {
                where { userName.startsWith("batch-") }
                select(HellUser::id)
            }
        }
    }.findCount()
    val streamed = mutableListOf<String>()
    database.query<HellUser> {
        where { userName.startsWith("batch-") }
        orderBy(userName.asc())
    }.findSequence().forEach { streamed += it.userName }
    var eachRows = 0
    database.query<HellUser> { }.findEach { eachRows++ }

    Log.info(
        "orm: insert=${alice.id}/${bob.id}, first=${found?.userName}, " +
            "page=${page.items.map { it.userName }}/${page.total}, total=$total, " +
            "filtered=${filtered.size}, nullEmails=${nullEmails.size}, " +
            "updatedNull=$updatedNull, delete=$deleted->$afterDelete " +
            "(withDeleted=$withDeleted, soft=$softDeleted, version=${alice.version}), " +
            "rollback=$afterRollback, graph=$graphItems/$graphRef items=$itemRows->$itemsAfterGraphDelete, " +
            "batch=$batchRows/$byIds/$bySubQuery stream=${streamed.size}/${streamed.firstOrNull()} " +
            "each=$eachRows hasId=$hasIdBefore->${alice.hasId()}",
    )
}
