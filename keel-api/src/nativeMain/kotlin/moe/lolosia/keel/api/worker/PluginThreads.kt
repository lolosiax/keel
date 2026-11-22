package moe.lolosia.keel.api.worker

import kotlin.native.concurrent.ThreadLocal

/**
 * 当前线程是否已经进入过插件 Worker。
 *
 * 用 `@ThreadLocal` 而不是 C 侧线程 id：Kotlin/Native 的线程标识没有跨平台统一 API，
 * 而这里只需要一个「本线程是不是 Worker」的布尔标记。标记在 `worker_main` 里置位，
 * 之后该线程上的所有调用都能看到它；compute / io 线程上恒为 false。
 */
@ThreadLocal
private var workerThread = false

internal object PluginThreads {

    fun isWorker(): Boolean = workerThread

    fun markWorker() {
        workerThread = true
    }

    fun clear() {
        workerThread = false
    }
}
