package moe.lolosia.keel.host

import moe.lolosia.keel.api.log.LogRecord
import moe.lolosia.keel.api.log.LogRecordFormat
import moe.lolosia.keel.api.log.LogTextFormat
import moe.lolosia.keel.host.sse.HostSse

/**
 * 把 Host 日志镜像成 SSE `log` 事件。
 *
 * 只发给已绑定登录用户的连接（[HostSse.broadcast] 本身会跳过匿名连接）；
 * 没有连接时只做一次原子读，不产生额外分配。
 */
internal object HostSseLogBridge {

    fun install() {
        HostLogSink.recordListener = ::onRecord
    }

    private fun onRecord(record: LogRecord) {
        if (!HostSse.hasConnections()) return
        val line = LogRecordFormat.render(record, LogTextFormat.PLAIN)
        val data = buildString {
            append("{\"level\":")
            append(jsonString(record.level.name))
            append(",\"module\":")
            append(jsonString(record.module))
            append(",\"line\":")
            append(jsonString(line))
            append('}')
        }
        HostSse.broadcastAsync("log", data, toUserId = null)
    }

    private fun jsonString(text: String): String = buildString {
        append('"')
        for (char in text) {
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else ->
                    if (char < ' ') {
                        append("\\u").append(char.code.toString(16).padStart(4, '0'))
                    } else {
                        append(char)
                    }
            }
        }
        append('"')
    }
}
