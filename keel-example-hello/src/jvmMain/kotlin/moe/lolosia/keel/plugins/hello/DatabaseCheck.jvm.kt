package moe.lolosia.keel.plugins.hello

import moe.lolosia.keel.api.Log
import moe.lolosia.keel.database.Database
import moe.lolosia.keel.database.DbValue
import moe.lolosia.keel.database.currentDatabase
import moe.lolosia.keel.database.currentDialect
import moe.lolosia.keel.orm.delete
import moe.lolosia.keel.orm.insert
import moe.lolosia.keel.orm.query
import moe.lolosia.keel.orm.update
import kotlin.time.Instant

/**
 * JVM 调试回路的数据库自检。
 *
 * 与 Native 的 raw SQL 部分一致：`select 1`、exec / query / 参数绑定 / NULL / BLOB /
 * Unicode / lastInsertId / 事务回滚；ORM 部分留给 Native 的能力包回归。
 */
internal actual fun checkDatabase() {
    val database = currentDatabase()
    if (database == null) {
        Log.info("database: 未配置 database.url，跳过 JVM 数据库自检")
        return
    }
    val dialect = currentDialect() ?: "?"
    try {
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
        database.exec(
            "insert into keel_check(name, score, flag, data) values (?, ?, ?, ?)",
            listOf(
                DbValue.Text("中文🙂"),
                DbValue.Float(1.5),
                DbValue.Bool(true),
                DbValue.Blob(byteArrayOf(1, 2, 3)),
            ),
        )
        val rowId = database.lastInsertId()

        val read = database.query(
            "select name, score, flag, data from keel_check where id = ?",
            listOf(DbValue.Integer(rowId)),
        ).use { result ->
            if (!result.next()) error("按 id 查询没有返回行")
            val row = result.row ?: error("结果行缺失")
            Triple(row.text(0), row.doubleOrNull(1), row.bytes(3))
        }
        if (read.first != "中文🙂") error("Unicode 往返失败：${read.first}")
        if (read.second != 1.5) error("浮点往返失败：${read.second}")
        if (read.third?.size != 3) error("BLOB 往返失败：${read.third?.size}")

        database.exec(
            "insert into keel_check(name, score, flag, data) values (?, ?, ?, ?)",
            listOf(DbValue.Null, DbValue.Float(0.0), DbValue.Bool(false), DbValue.Null),
        )
        val nullName = database.query("select name from keel_check where name is null").use { result ->
            if (!result.next()) error("NULL 行没有返回")
            result.row?.text(0)
        }
        if (nullName != null) error("NULL 往返失败：$nullName")

        val before = count(database)
        runCatching {
            database.transaction { tx ->
                tx.exec("insert into keel_check(name) values ('rollback')")
                error("intentional rollback")
            }
        }
        val after = count(database)
        if (before != after) error("事务回滚失败：$before -> $after")

        Log.info(
            "database-jvm[$dialect]: select 1 -> $ping, id=$rowId, " +
                "read=${read.first}/${read.second}/${read.third?.size}, " +
                "null=${nullName == null}, rollback=$before->$after",
        )
        ormConformance(database)
    } catch (e: Exception) {
        Log.warn("database-jvm: 自检失败：${e.message}")
    }
}

private fun count(database: Database): Long =
    database.query("select count(*) from keel_check").use { result ->
        if (!result.next()) error("count 没有返回行")
        result.row?.long(0) ?: 0L
    }

/** ORM 垂直切片的 JVM 版本：insert / 条件查询 / 分页 / 软删除 / 事务回滚。 */
private fun ormConformance(database: Database) {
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
        createdAt = Instant.fromEpochMilliseconds(1_700_000_000_000)
    }
    database.insert(alice)
    alice.id = database.lastInsertId()

    val bob = HellUser().apply {
        userName = "bob"
        email = "bob@example.com"
        isUse = false
    }
    database.insert(bob)
    bob.id = database.lastInsertId()

    val found = database.query<HellUser> {
        where { userName eq "alice" }
    }.findFirst()
    if (found?.email != "alice@example.com") error("ORM 条件查询失败：$found")

    val page = database.query<HellUser> {
        orderBy(userName.desc())
        limit(1).offset(1)
    }.findPage()
    if (page.items.size != 1 || page.items.first().userName != "alice") {
        error("ORM 分页失败：${page.items.map { it.userName }}")
    }

    val filtered = database.query<HellUser> {
        where { isUse eq true }
    }.findCount()
    if (filtered != 1L) error("ORM 布尔条件失败：$filtered")

    alice.email = null
    database.update(alice)
    val updatedNull = database.query<HellUser> {
        where { email.isNull() }
    }.findCount()
    if (updatedNull != 1L) error("ORM 更新为 NULL 失败：$updatedNull")

    runCatching {
        database.transaction { tx ->
            tx.insert(
                HellUser().apply {
                    userName = "rollback"
                }
            )
            error("intentional rollback")
        }
    }
    val afterRollback = database.query<HellUser> { }.findCount()
    if (afterRollback != 2L) error("ORM 事务回滚失败：$afterRollback")

    val deleted = database.delete(bob)
    val active = database.query<HellUser> { }.findCount()
    val withDeleted = database.query<HellUser> { withDeleted() }.findCount()
    Log.info(
        "orm-jvm[$dialect]: insert=2, page=${page.items.first().userName}, filter=$filtered, " +
            "deleted=$deleted, active=$active, withDeleted=$withDeleted",
    )
}
