package moe.lolosia.keel.api.worker

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import moe.lolosia.keel.api.PluginLogger
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.host.LogFetchRequest
import moe.lolosia.keel.api.host.LogGetReply
import moe.lolosia.keel.api.host.LogGetRequest
import moe.lolosia.keel.api.log.LogFormat
import moe.lolosia.keel.api.log.LogHistory
import moe.lolosia.keel.api.log.LogLevel
import moe.lolosia.keel.api.log.LogPage
import moe.lolosia.keel.api.log.LogRecord
import moe.lolosia.keel.api.log.LogSite
import moe.lolosia.keel.api.log.LogSiteCodec
import moe.lolosia.keel.api.log.LogSink
import moe.lolosia.keel.api.log.StackTraceFormat
import moe.lolosia.keel.api.service.ServiceWire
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

/** 插件侧日志历史：经事件泵向 Host 拉取。 */
internal object JvmLogSource : LogHistory {

    override fun page(cursor: Long, limit: Int, format: LogFormat): LogPage =
        ServiceWire.decode(
            LogPage.serializer(),
            JvmHostLink.request(
                HostSubjects.LOG_FETCH,
                ServiceWire.encode(
                    LogFetchRequest.serializer(),
                    LogFetchRequest(cursor = cursor, format = format, maxEntries = limit),
                ),
            ),
        )

    override fun get(id: Long): LogRecord? =
        ServiceWire.decode(
            LogGetReply.serializer(),
            JvmHostLink.request(
                HostSubjects.LOG_GET,
                ServiceWire.encode(LogGetRequest.serializer(), LogGetRequest(id)),
            ),
        ).record

    /**
     * JVM 调试回路暂不实现持续订阅；先给出一页历史后结束。
     *
     * 业务代码通常只在管理界面使用 `observe`，调试回路里有一个可用快照即可。
     */
    override fun observe(cursor: Long, format: LogFormat): Flow<LogPage> = flow {
        emit(page(cursor, 256, format))
    }
}
