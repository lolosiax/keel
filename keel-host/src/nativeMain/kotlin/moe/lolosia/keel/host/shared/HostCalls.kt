package moe.lolosia.keel.host.shared

import moe.lolosia.keel.api.share.SharedCall

/**
 * Host 侧的调用会话表：`callId → 两端插件`。
 *
 * 共享对象调用在 Host 这里被换过一次 correlation；心跳 / RST 只携带 `callId`，
 * 需要这张表才能找回调用方与提供方。表按调用树记录 `parentCallId` / `rootCallId`，
 * 用于在 RST 时沿树清理，以及在插件停用时通知所有相关对端。
 *
 * 只在泵线程访问，因此不加锁。
 */
internal object HostCalls {

    class Session(
        val callId: String,
        val rootCallId: String,
        val parentCallId: String,
        val caller: ULong,
        val provider: ULong,
        val forwardCorrelation: ULong,
        var lastSeenMs: Long,
    )

    private val sessions = mutableMapOf<String, Session>()

    /** 转发开始时登记；`callId` 为空表示旧调用方，不参与心跳。 */
    fun open(call: SharedCall, caller: ULong, provider: ULong, correlation: ULong, now: Long) {
        if (call.callId.isEmpty()) return
        sessions[call.callId] = Session(
            callId = call.callId,
            rootCallId = call.rootCallId.ifEmpty { call.callId },
            parentCallId = call.parentCallId,
            caller = caller,
            provider = provider,
            forwardCorrelation = correlation,
            lastSeenMs = now,
        )
    }

    fun get(callId: String): Session? = sessions[callId]

    fun touch(callId: String, now: Long) {
        sessions[callId]?.lastSeenMs = now
    }

    fun close(callId: String?) {
        if (callId.isNullOrEmpty()) return
        sessions.remove(callId)
    }

    /** 发送方对应的对端；发送方不属于这条会话时返回 null。 */
    fun peerOf(session: Session, sender: ULong): ULong? =
        when (sender) {
            session.caller -> session.provider
            session.provider -> session.caller
            else -> null
        }

    /** 调用树里以 [callId] 为祖先的会话（不含自身）。 */
    fun descendants(callId: String): List<Session> {
        val result = mutableListOf<Session>()
        val queue = ArrayDeque<String>()
        queue.addLast(callId)
        val seen = mutableSetOf(callId)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            sessions.values.forEach { session ->
                if (session.parentCallId == current && seen.add(session.callId)) {
                    result += session
                    queue.addLast(session.callId)
                }
            }
        }
        return result
    }

    /** 同一根下的全部会话；根调用被中止时用来清掉整棵树。 */
    fun byRoot(rootCallId: String): List<Session> =
        sessions.values.filter { it.rootCallId == rootCallId }

    /**
     * 插件停用：移除并返回与它相关的全部会话。
     *
     * 调用方据此向对端发 RST，避免另一端继续等一个已经消失的插件。
     */
    fun removePlugin(pluginId: ULong): List<Session> {
        val removed = sessions.values.filter { it.caller == pluginId || it.provider == pluginId }
        removed.forEach { sessions.remove(it.callId) }
        return removed
    }
}
