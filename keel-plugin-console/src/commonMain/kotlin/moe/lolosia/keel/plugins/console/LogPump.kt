package moe.lolosia.keel.plugins.console

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.take
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.log.LogTextFormat

/**
 * 把日志归档接到窗口。
 *
 * 走 `Log.observe(ANSI)`：Host 渲染，颜色与列宽和 Host 控制台逐字节一致。
 * 首次回放受 [maxReplayLines] 限制；截断后从 `-1` 重新订阅，只跟后续新日志。
 */
internal class LogPump(
    private val context: PluginContext,
    private val queue: LogQueue,
    private val startId: Long,
    private val maxReplayLines: Int,
) {

    private var job: Job? = null

    fun start() {
        if (job != null) return
        job = context.scope.launch { collect() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun collect() {
        // 游标始终跟着最后一条实际收到的日志走，重新订阅时不会跳过截断点之后的日志
        var cursor = startId
        if (cursor >= 0 && maxReplayLines > 0) {
            Log.observe(LogTextFormat.ANSI, cursor)
                .take(maxReplayLines)
                .collect { (id, text) ->
                    cursor = id
                    queue.offer(text)
                }
        }
        Log.observe(LogTextFormat.ANSI, cursor).collect { (id, text) ->
            cursor = id
            queue.offer(text)
        }
    }
}
