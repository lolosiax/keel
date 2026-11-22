package moe.lolosia.keel.api.worker

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*

/**
 * 插件级协程作用域。
 *
 * 与 Worker 线程解耦：默认跑在 `Dispatchers.Default`（compute）上，HTTP 处理、
 * 后台任务都能并行；需要 Worker 线程亲和的操作显式用 `ctx.onWorker { }`。
 *
 * 每个插件 dylib 唯一：启动时 [reset] 换一个新的 `SupervisorJob`，停用时取消上一个，
 * 避免旧协程在插件停用后继续跑。
 */
internal object WorkerScope : CoroutineScope {

    private var job: CompletableJob = SupervisorJob()

    override val coroutineContext: CoroutineContext
        get() = job + Dispatchers.Default

    /** 取消当前所有协程并换一个新的父 Job。 */
    fun reset() {
        job.cancel()
        job = SupervisorJob()
    }
}
