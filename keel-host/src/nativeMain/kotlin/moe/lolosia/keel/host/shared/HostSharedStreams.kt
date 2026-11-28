package moe.lolosia.keel.host.shared

import moe.lolosia.keel.api.Log

/**
 * 共享流的 Host 侧路由表。
 *
 * key 是 `(对象句柄, owner 内会话号)`。句柄本身能反查 owner，这里额外记下会话，
 * 是为了在插件停用 / 对象 release 时按 owner、caller、handle 批量清理。
 *
 * 只在泵线程访问，因此不加锁。
 */
internal object HostSharedStreams {

    private data class Key(val handle: Long, val stream: Long)

    private class Entry(val owner: ULong, val callers: MutableSet<ULong> = mutableSetOf())

    private val streams = mutableMapOf<Key, Entry>()

    /** 首次拉取时记录；同一个流可能被同一个调用方反复拉，callers 去重。 */
    fun record(handle: Long, stream: Long, owner: ULong, caller: ULong) {
        val entry = streams.getOrPut(Key(handle, stream)) { Entry(owner) }
        entry.callers += caller
    }

    fun remove(handle: Long, stream: Long) {
        streams.remove(Key(handle, stream))
    }

    fun removeHandle(handle: Long) {
        streams.keys.removeAll { it.handle == handle }
    }

    fun removePlugin(pluginId: ULong) {
        val removed = streams.filterValues {
            it.owner == pluginId || pluginId in it.callers
        }.keys
        if (removed.isEmpty()) return
        removed.forEach { streams.remove(it) }
        Log.info("released ${removed.size} shared stream(s) for plugin $pluginId", tag = "Shared")
    }
}
