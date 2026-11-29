package moe.lolosia.keel.api.share

import kotlinx.cinterop.*
import moe.lolosia.keel.abi.c.KeelHandle
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.worker.PluginWorker

/**
 * 一个由本运行时钉住的跨运行时对象句柄。
 *
 * 句柄只是 Host C shim 里的不透明令牌，另一个运行时**不能**解引用它；
 * 跨运行时使用应把句柄随事件传回拥有者，由拥有者在自己的 Worker 上处理。
 * 每个副本都要配对 [retain] / [release]；引用归零时 Host 投递 DISPOSE，
 * 由本插件回收对应的 `StableRef`。
 */
class SharedHandle internal constructor(
    internal val raw: KeelHandle,
    /** 可以随事件传递的令牌；对端不能用它解引用对象。 */
    val token: ULong,
) {

    /** 增加一次引用，返回同一个句柄。 */
    fun retain(): SharedHandle = apply { SharedHandles.retain(raw) }

    /** 释放一次引用；归零后句柄失效。 */
    fun release() {
        SharedHandles.release(raw)
    }
}

/**
 * 跨运行时句柄的低级入口。
 *
 * 只负责「把本运行时的对象钉住并登记到 Host C shim」与回收；代理 / 请求协议由业务约定。
 * 必须在 Worker 线程上调用。
 */
object SharedHandles {

    private class Pinned(val raw: KeelHandle, val stable: StableRef<*>)

    private val pinned = mutableMapOf<ULong, Pinned>()

    /** 把 [value] 钉住并登记为句柄；引用计数从 1 开始。 */
    fun <T : Any> share(value: T): SharedHandle {
        val host = PluginWorker.hostApi ?: error("插件尚未进入 Worker 运行时")
        val register = host.pointed.handle_new ?: error("Host 未提供句柄表")
        val stable = StableRef.create(value)
        val raw = register(stable.asCPointer(), PluginWorker.pluginId, PluginWorker.inbox)
        if (raw == null) {
            stable.dispose()
            error("Host 句柄表无法登记对象")
        }
        val key = raw.rawValue.toLong().toULong()
        pinned[key] = Pinned(raw, stable)
        return SharedHandle(raw, key)
    }

    internal fun retain(raw: KeelHandle) {
        PluginWorker.hostApi?.pointed?.handle_retain?.invoke(raw)
    }

    internal fun release(raw: KeelHandle) {
        PluginWorker.hostApi?.pointed?.handle_release?.invoke(raw)
    }

    /** DISPOSE：回收对应 StableRef；不是本插件登记的句柄时返回 false。 */
    internal fun onDispose(subject: ULong): Boolean {
        val entry = pinned.remove(subject) ?: return false
        entry.stable.dispose()
        return true
    }

    /** 插件停用：释放全部引用并 dispose StableRef，Host 表项随引用归零清理。 */
    internal fun reset() {
        if (pinned.isEmpty()) return
        val entries = pinned.values.toList()
        pinned.clear()
        val host = PluginWorker.hostApi
        entries.forEach { entry ->
            runCatching { host?.pointed?.handle_release?.invoke(entry.raw) }
                .onFailure { Log.warn("句柄释放失败：${it.message}") }
            entry.stable.dispose()
        }
    }
}
