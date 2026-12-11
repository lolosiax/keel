package moe.lolosia.keel.plugins.ai.db

import moe.lolosia.keel.plugins.ai.api.dto.TokenUsageBucket
import moe.lolosia.keel.plugins.ai.api.dto.TokenUsageSnapshot
import moe.lolosia.keel.plugins.ai.dayKey
import moe.lolosia.keel.plugins.ai.hourBucket
import moe.lolosia.keel.plugins.ai.llm.ChatUsage
import moe.lolosia.keel.plugins.ai.nowText
import moe.lolosia.keel.database.currentDialect
import moe.lolosia.keel.database.DbValue

/**
 * `sys_token_usage` 的读写。
 *
 * 写入是**累加式 upsert**：唯一键 (`hour_bucket`) 命中时把各列加上本次增量；
 * 「今日」直接按小时桶前缀求和，进程重启后不会归零。
 */
internal object TokenUsageRepository {

    private val SQLITE_UPSERT: String =
        "INSERT INTO sys_token_usage " +
            "(hour_bucket, requests, prompt_tokens, cache_hit_tokens, completion_tokens, updated_at) " +
            "VALUES (?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT(hour_bucket) DO UPDATE SET " +
            "requests = requests + excluded.requests, " +
            "prompt_tokens = prompt_tokens + excluded.prompt_tokens, " +
            "cache_hit_tokens = cache_hit_tokens + excluded.cache_hit_tokens, " +
            "completion_tokens = completion_tokens + excluded.completion_tokens, " +
            "updated_at = excluded.updated_at"

    private val MARIADB_UPSERT: String =
        "INSERT INTO `sys_token_usage` " +
            "(`hour_bucket`, `requests`, `prompt_tokens`, `cache_hit_tokens`, `completion_tokens`, `updated_at`) " +
            "VALUES (?, ?, ?, ?, ?, ?) " +
            "ON DUPLICATE KEY UPDATE " +
            "`requests` = `requests` + VALUES(`requests`), " +
            "`prompt_tokens` = `prompt_tokens` + VALUES(`prompt_tokens`), " +
            "`cache_hit_tokens` = `cache_hit_tokens` + VALUES(`cache_hit_tokens`), " +
            "`completion_tokens` = `completion_tokens` + VALUES(`completion_tokens`), " +
            "`updated_at` = VALUES(`updated_at`)"

    /** 把一次调用的用量累加到当前小时桶。 */
    fun record(usage: ChatUsage?) {
        val sql = if (currentDialect() == "sqlite") SQLITE_UPSERT else MARIADB_UPSERT
        execute(
            sql,
            listOf(
                textParam(hourBucket()),
                longParam(1),
                longParam(usage?.promptTokens?.toLong() ?: 0L),
                longParam(usage?.cacheHitTokens?.toLong() ?: 0L),
                longParam(usage?.completionTokens?.toLong() ?: 0L),
                textParam(nowText()),
            ),
        )
    }

    /** 今日（北京时间）累计；按 `hour_bucket` 前缀求和。 */
    fun today(): TokenUsageSnapshot {
        val day = dayKey()
        return selectOne(
            "SELECT COALESCE(SUM(requests), 0), COALESCE(SUM(prompt_tokens), 0), " +
                "COALESCE(SUM(cache_hit_tokens), 0), COALESCE(SUM(completion_tokens), 0) " +
                "FROM sys_token_usage WHERE hour_bucket LIKE ?",
            listOf(textParam("$day%")),
        ) { row ->
            TokenUsageSnapshot(
                day = day,
                requests = row.longOrNull(0) ?: 0L,
                promptTokens = row.longOrNull(1) ?: 0L,
                cacheHitTokens = row.longOrNull(2) ?: 0L,
                completionTokens = row.longOrNull(3) ?: 0L,
            )
        } ?: TokenUsageSnapshot(day = day)
    }

    /** 最近 [limit] 个小时桶，按时间升序返回。 */
    fun recent(limit: Int): List<TokenUsageBucket> {
        val count = limit.coerceIn(1, 240)
        return select(
            "SELECT hour_bucket, requests, prompt_tokens, cache_hit_tokens, completion_tokens, updated_at " +
                "FROM sys_token_usage ORDER BY hour_bucket DESC LIMIT ?",
            listOf(DbValue.Integer(count.toLong())),
        ) { row ->
            TokenUsageBucket(
                hourBucket = row.text(0).orEmpty(),
                requests = row.longOrNull(1) ?: 0L,
                promptTokens = row.longOrNull(2) ?: 0L,
                cacheHitTokens = row.longOrNull(3) ?: 0L,
                completionTokens = row.longOrNull(4) ?: 0L,
                updatedAt = row.text(5).orEmpty(),
            )
        }.reversed()
    }
}
