package moe.lolosia.keel.api.worker

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
// 成员 `Dispatchers.IO` 在 native 上是 internal，公开的是同名扩展属性
import kotlinx.coroutines.IO
import moe.lolosia.keel.api.KeelDispatchers

/**
 * 插件侧的调度器目录。
 *
 * - `worker` 是插件自己的事件泵线程（[WorkerDispatcher]）；
 * - `compute` 直接用 K/N 的 `Dispatchers.Default`（并行度按核数）；
 * - `io` 用 K/N 的有界 IO 池（kotlinx-coroutines 1.10 起提供）。
 *
 * 这里不额外加许可：`Dispatchers.IO` 本身就是固定线程池，等待超时与准入由
 * 每插件在途上限（Host 侧）负责。
 */
internal object NativeDispatchers : KeelDispatchers {

    override val worker: CoroutineDispatcher get() = WorkerDispatcher

    override val compute: CoroutineDispatcher get() = Dispatchers.Default

    override val io: CoroutineDispatcher get() = Dispatchers.IO

    override val onWorkerThread: Boolean get() = PluginThreads.isWorker()
}
