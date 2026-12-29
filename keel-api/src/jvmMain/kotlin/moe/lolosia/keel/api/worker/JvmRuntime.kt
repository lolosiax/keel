package moe.lolosia.keel.api.worker

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.lolosia.keel.api.KeelDispatchers
import moe.lolosia.keel.api.Plugin
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.PluginMetadata
import moe.lolosia.keel.api.Scheduler
import moe.lolosia.keel.api.TaskHandle
import moe.lolosia.keel.api.auth.Authenticator
import moe.lolosia.keel.api.auth.Authorizer
import moe.lolosia.keel.api.share.GeneratedInjector
import moe.lolosia.keel.api.share.GeneratedPublicApi
import moe.lolosia.keel.abi.jvm.KeelHostBridge

/** 插件 Worker 线程标记；每个 ClassLoader 各有一份。 */
internal object JvmThreads {

    @Volatile
    var workerThread: Thread? = null

    fun markWorker() {
        workerThread = Thread.currentThread()
    }

    fun isWorker(): Boolean = workerThread === Thread.currentThread()

    fun reset() {
        workerThread = null
    }
}

/** Worker 事件循环里的一个条目：入站事件或投递到 Worker 的任务。 */
internal sealed interface JvmItem {
    class Event(
        val type: Int,
        val subject: Long,
        val correlation: Long,
        val status: Int,
        val source: Long,
        val payload: ByteArray,
    ) : JvmItem

    class Task(val block: Runnable) : JvmItem
}

/** 绑定到 Worker 线程的调度器：把任务放进事件循环队列。 */
internal object JvmWorkerDispatcher : CoroutineDispatcher() {

    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        JvmWorker.enqueue(JvmItem.Task(block))
    }
}

internal object JvmDispatchers : KeelDispatchers {

    override val worker: CoroutineDispatcher = JvmWorkerDispatcher

    override val compute: CoroutineDispatcher = Dispatchers.Default

    override val io: CoroutineDispatcher = Dispatchers.IO

    override val onWorkerThread: Boolean get() = JvmThreads.isWorker()
}

/** 基于协程的调度器；到期任务回到 Worker 线程执行，与 Native 语义一致。 */
internal object JvmScheduler : Scheduler {

    override fun schedule(delayMillis: Long, periodMillis: Long, task: () -> Unit): TaskHandle {
        val handle = JvmTaskHandle()
        JvmWorker.scope.launch {
            delay(delayMillis.coerceAtLeast(0))
            while (handle.isActive) {
                withContext(JvmDispatchers.worker) { task() }
                if (periodMillis <= 0) break
                delay(periodMillis)
            }
            handle.finish()
        }
        return handle
    }
}

private class JvmTaskHandle : TaskHandle {

    @Volatile
    private var done = false

    val isActive: Boolean get() = !done

    override val cancelled: Boolean get() = done

    override fun cancel() {
        done = true
    }

    fun finish() {
        done = true
    }
}

/**
 * 当前插件运行时的全局状态。
 *
 * 每个插件 ClassLoader 各有一份，因此可以安全地使用单例字段；只在 Worker 线程上
 * 初始化，事件循环退出时清空。
 */
internal object JvmWorker {

    val queue = LinkedBlockingQueue<JvmItem>()

    @Volatile
    var bridge: KeelHostBridge? = null

    @Volatile
    var plugin: Plugin? = null

    @Volatile
    var context: PluginContext? = null

    @Volatile
    var metadata: PluginMetadata? = null

    @Volatile
    var authenticator: Authenticator? = null

    @Volatile
    var authorizer: Authorizer? = null

    @Volatile
    var generatedPublicApi: GeneratedPublicApi = GeneratedPublicApi.Empty

    @Volatile
    var generatedInjector: GeneratedInjector = GeneratedInjector.Empty

    @Volatile
    var running: Boolean = false

    /** 插件级协程作用域；入口是 compute，与 Native 的 WorkerScope 对齐。 */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun enqueue(item: JvmItem) {
        queue.put(item)
    }

    fun enqueueTask(block: Runnable) = enqueue(JvmItem.Task(block))

    fun pluginId(): Long = bridge?.pluginId ?: 0L

    fun loggerTag(): String = metadata?.logTagOrName() ?: "Plugin"

    fun reset() {
        runCatching { scope.cancel() }
        queue.clear()
        plugin = null
        context = null
        metadata = null
        authenticator = null
        authorizer = null
        generatedPublicApi = GeneratedPublicApi.Empty
        generatedInjector = GeneratedInjector.Empty
        JvmThreads.reset()
    }
}

private fun PluginMetadata.logTagOrName(): String =
    name.ifBlank { id }.ifBlank { "Plugin" }
