package moe.lolosia.keel.host

import java.util.ArrayDeque
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import moe.lolosia.keel.api.log.LogError
import moe.lolosia.keel.api.log.LogLevel
import moe.lolosia.keel.api.log.LogRecord
import moe.lolosia.keel.api.log.LogSite

/** Host 日志环形缓冲区（JVM 调试版）。 */
internal actual object LogArchive {

    private val lock = Any()
    private val records = ArrayDeque<LogRecord>()
    private var maxRecords = 10_000
    private var nextId = 1L
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")

    actual fun configure(maxRecords: Int, maxMemoryBytes: Long) {
        synchronized(lock) {
            this.maxRecords = maxRecords.coerceAtLeast(1)
            trim()
        }
    }

    actual fun append(
        level: LogLevel,
        module: String,
        site: LogSite?,
        source: String?,
        moduleAnsi: String?,
        sourceAnsi: String?,
        message: String,
        error: LogError?,
        banner: Boolean,
    ): LogRecord = synchronized(lock) {
        val now = System.currentTimeMillis()
        val record = LogRecord(
            id = nextId++,
            timeMillis = now,
            time = LocalTime.now().format(timeFormat),
            level = level,
            module = module,
            site = site,
            source = source,
            message = message,
            error = error,
            banner = banner,
        )
        records.addLast(record)
        trim()
        // 合并唤醒：只置标记，正文由订阅方按游标拉取
        LogWake.mark()
        record
    }

    actual fun page(cursor: Long, limit: Int): List<LogRecord> = synchronized(lock) {
        if (cursor == Long.MAX_VALUE) return emptyList()
        records.asSequence().filter { it.id > cursor }.take(limit.coerceAtLeast(0)).toList()
    }

    actual fun get(id: Long): LogRecord? = synchronized(lock) {
        records.firstOrNull { it.id == id }
    }

    actual fun firstId(): Long = synchronized(lock) { records.firstOrNull()?.id ?: nextId }

    actual fun nextId(): Long = synchronized(lock) { nextId }

    private fun trim() {
        while (records.size > maxRecords) records.removeFirst()
    }
}
