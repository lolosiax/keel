package moe.lolosia.keel.plugins.basic.biz

import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.database.DbValue
import moe.lolosia.keel.database.currentDialect
import moe.lolosia.keel.plugins.basic.biz.db.database

/**
 * basic-biz 的版本化迁移。
 *
 * 脚本在 `resources/sql/<dialect>/V<版本>.sql`，按版本号顺序执行；每个插件在
 * `keel_migrations` 里记录已应用版本，重启 / 重新启用不会重复执行。
 * 数据库不可达时只记日志，不阻断插件启用（与懒建池语义一致）。
 */
internal object Schema {

    fun apply(context: PluginContext) {
        val database = runCatching { database() }.getOrElse {
            Log.warn("数据库不可用，跳过迁移：${it.message}", tag = "Schema")
            return
        }
        val pluginId = context.metadata.id
        val dialect = currentDialect() ?: "mariadb"

        database.exec(
            "create table if not exists keel_migrations (" +
                "plugin varchar(64) not null, version integer not null, " +
                "applied_at varchar(32) not null, primary key (plugin, version))"
        )
        val applied = mutableSetOf<Int>()
        database.query(
            "select version from keel_migrations where plugin = ?",
            listOf(DbValue.Text(pluginId)),
        ).use { result ->
            while (result.next()) result.row?.longOrNull(0)?.let { applied += it.toInt() }
        }

        val scripts = context.classpath.list("sql/$dialect")
            .mapNotNull { path ->
                val matched = Regex("""^V(\d+)\.sql$""").find(path.substringAfterLast('/'))
                    ?: return@mapNotNull null
                val version = matched.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                version to path
            }
            .sortedBy { it.first }

        if (scripts.isEmpty()) {
            Log.warn("没有找到 sql/$dialect 下的迁移脚本", tag = "Schema")
            return
        }

        var count = 0
        scripts.forEach { (version, path) ->
            if (version in applied) return@forEach
            val text = context.classpath.read(path)?.decodeToString()
                ?: throw IllegalStateException("迁移脚本读取失败：$path")
            statements(text).forEach { database.exec(it) }
            database.exec(
                "insert into keel_migrations (plugin, version, applied_at) values (?, ?, ?)",
                listOf(DbValue.Text(pluginId), DbValue.Integer(version.toLong()), DbValue.Text(nowDb())),
            )
            count++
            Log.info("迁移 V$version 已应用", tag = "Schema")
        }
        Log.info(
            "表结构检查完成（$dialect，${scripts.size} 个版本，本次应用 $count 个）",
            tag = "Schema",
        )
    }

    /** 去掉行注释后按 `;` 拆分；DDL 里没有字符串字面量，够用。 */
    private fun statements(text: String): List<String> = text
        .lineSequence()
        .filterNot { it.trimStart().startsWith("--") }
        .joinToString("\n")
        .split(';')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
}
