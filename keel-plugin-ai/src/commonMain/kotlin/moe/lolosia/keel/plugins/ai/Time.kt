package moe.lolosia.keel.plugins.ai

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * 北京时间口径：Token 用量按东八区的小时桶聚合。
 *
 * 固定偏移，不依赖 tzdb（与 basic-biz 的展示时区保持一致）。
 */
private val BEIJING: TimeZone = TimeZone.of("+08:00")

private fun pad(value: Int): String = if (value < 10) "0$value" else value.toString()

private fun nowLocal(): LocalDateTime = Clock.System.now().toLocalDateTime(BEIJING)

/** 北京时间当天（`yyyy-MM-dd`），用于「今日」累计与跨日归零。 */
internal fun dayKey(): String {
    val t = nowLocal()
    return "${t.year}-${pad(t.month.ordinal + 1)}-${pad(t.day)}"
}

/** 北京时间小时桶（`yyyy-MM-ddTHH`），字典序等价于时间序。 */
internal fun hourBucket(): String = "${dayKey()}T${pad(nowLocal().hour)}"

/** 当前时间的展示文本（东八区 `yyyy-MM-dd HH:mm:ss`），写入 `updated_at`。 */
internal fun nowText(): String {
    val t = nowLocal()
    return "${dayKey()} ${pad(t.hour)}:${pad(t.minute)}:${pad(t.second)}"
}

/** epoch 毫秒 → 东八区 `yyyy-MM-dd HH:mm:ss`；仅用于日志。 */
internal fun epochMsToText(epochMs: Long): String {
    val t = Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(BEIJING)
    return "${t.year}-${pad(t.month.ordinal + 1)}-${pad(t.day)} " +
        "${pad(t.hour)}:${pad(t.minute)}:${pad(t.second)}"
}
