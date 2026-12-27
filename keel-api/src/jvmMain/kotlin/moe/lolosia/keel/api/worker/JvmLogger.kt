package moe.lolosia.keel.api.worker

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import moe.lolosia.keel.api.PluginLogger
import moe.lolosia.keel.api.log.LogFormat
import moe.lolosia.keel.api.log.LogHistory
import moe.lolosia.keel.api.log.LogLevel
import moe.lolosia.keel.api.log.LogPage
import moe.lolosia.keel.api.log.LogRecord
import moe.lolosia.keel.api.log.LogSite
import moe.lolosia.keel.api.log.LogSiteCodec
import moe.lolosia.keel.api.log.LogSink
import moe.lolosia.keel.api.log.StackTraceFormat
import moe.lolosia.keel.abi.jvm.KeelProtocol

/**
 * 插件侧日志出口：把日志作为 `EVENT_LOG` 投递给 Host。
 *
 * `subject` 复用为日志级别（Host 侧按它选择级别列），载荷是纯文本或 `LogSiteCodec`
 * 编码的带调用点文本。
 */
internal class JvmPluginLogger : PluginLogger, LogSink {

    override fun trace(message: String) = send(LogLevel.TRACE, message)

    override fun debug(message: String) = send(LogLevel.DEBUG, message)

    override fun info(message: String) = send(LogLevel.INFO, message)

    override fun warn(message: String) = send(LogLevel.WARN, message)

    override fun error(message: String, cause: Throwable?) = send(LogLevel.ERROR, withCause(message, cause))

    override fun fatal(message: String, cause: Throwable?) = send(LogLevel.FATAL, withCause(message, cause))

    override fun log(level: LogLevel, site: LogSite?, tag: String?, message: String, cause: Throwable?) {
        val text = withCause(message, cause)
        val payload = if (site == null) text else LogSiteCodec.encode(site, tag, text)
        send(level, payload)
    }

    private fun withCause(message: String, cause: Throwable?): String =
        if (cause == null) message else "$message\n${StackTraceFormat.throwable(cause)}"

    private fun send(level: LogLevel, message: String) {
        val bridge = JvmWorker.bridge ?: return
        bridge.post(KeelProtocol.EVENT_LOG, level.ordinal.toLong(), message.encodeToByteArray())
    }
}

/** 每页最多拉取多少条；与 Host 的默认值一致。 */
private const val PAGE_ENTRIES = 256

/** 插件侧日志历史：经事件通道向 Host 拉取。 */
internal object JvmLogSource : LogHistory {

    override fun page(cursor: Long, limit: Int, format: LogFormat): LogPage =
        JvmLogSubscriptions.page(subscriptionId = 0, cursor = cursor, limit = limit, format = format)

    override fun get(id: Long): LogRecord? = JvmLogSubscriptions.get(id)

    /**
     * 持续订阅：Host 写入日志后只投一条 `LOG_WAKE`，这里按游标拉取一页。
     *
     * 与 Native 的 `PluginLogSource.observe` 一致；插件停用 / Host 不再应答时安静结束。
     */
    override fun observe(cursor: Long, format: LogFormat): Flow<LogPage> = flow {
        val handle = JvmLogSubscriptions.open(cursor)
        try {
            var current = handle.cursor
            while (true) {
                while (true) {
                    val page = try {
                        JvmLogSubscriptions.page(handle.id, current, PAGE_ENTRIES, format)
                    } catch (_: Exception) {
                        return@flow
                    }
                    // 游标按本页最后一条推进：page.nextId 是归档的全局下一个 id，不是本页末尾
                    val lastId = page.lines.lastOrNull()?.id ?: page.records.lastOrNull()?.id
                    if (lastId == null) break
                    emit(page)
                    current = lastId
                }
                handle.awaitWake()
            }
        } finally {
            JvmLogSubscriptions.close(handle)
        }
    }
}
