package moe.lolosia.keel.plugins.ai

import moe.lolosia.keel.api.Log
import moe.lolosia.keel.database.currentDialect
import moe.lolosia.keel.plugins.ai.db.database

/**
 * `sys_token_usage` 表结构（幂等，启动时尽力执行）。
 *
 * 纯派生数据，随时可清空；`hour_bucket` 是北京时间小时桶（`yyyy-MM-ddTHH`），
 * 唯一键支撑 upsert 累加。SQL 按能力包声明的方言二选一（sqlite / mariadb）。
 */
internal object Schema {

    private val SQLITE: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS sys_token_usage (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          hour_bucket TEXT NOT NULL,
          requests INTEGER NOT NULL DEFAULT 0,
          prompt_tokens INTEGER NOT NULL DEFAULT 0,
          cache_hit_tokens INTEGER NOT NULL DEFAULT 0,
          completion_tokens INTEGER NOT NULL DEFAULT 0,
          updated_at TEXT NOT NULL DEFAULT ''
        )
        """.trimIndent(),
        "CREATE UNIQUE INDEX IF NOT EXISTS uk_token_usage_bucket ON sys_token_usage (hour_bucket)",
    )

    private val MARIADB: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS `sys_token_usage` (
          `id` bigint(20) NOT NULL AUTO_INCREMENT,
          `hour_bucket` varchar(13) NOT NULL,
          `requests` bigint(20) NOT NULL DEFAULT 0,
          `prompt_tokens` bigint(20) NOT NULL DEFAULT 0,
          `cache_hit_tokens` bigint(20) NOT NULL DEFAULT 0,
          `completion_tokens` bigint(20) NOT NULL DEFAULT 0,
          `updated_at` varchar(32) NOT NULL DEFAULT '',
          PRIMARY KEY (`id`),
          UNIQUE KEY `uk_token_usage_bucket` (`hour_bucket`)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
        """.trimIndent(),
    )

    /** 数据库不可达时只记日志，不阻断插件启用。 */
    fun apply() {
        val dialect = currentDialect()
        val statements = if (dialect == "sqlite") SQLITE else MARIADB
        val database = runCatching { database() }.getOrElse {
            Log.warn("数据库不可用，跳过建表：${it.message}", tag = "Schema")
            return
        }
        statements.forEachIndexed { index, sql ->
            runCatching { database.exec(sql) }.onFailure {
                Log.warn("第 ${index + 1} 条建表语句失败：${it.message}", tag = "Schema")
            }
        }
        Log.info("表结构检查完成（${statements.size} 条语句，${dialect ?: "未知方言"}）", tag = "Schema")
    }
}
