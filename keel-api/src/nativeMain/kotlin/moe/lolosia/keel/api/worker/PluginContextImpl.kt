package moe.lolosia.keel.api.worker

import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import moe.lolosia.keel.api.*
import moe.lolosia.keel.api.callback.*
import moe.lolosia.keel.api.config.*
import moe.lolosia.keel.api.host.*
import moe.lolosia.keel.api.http.WebClient
import moe.lolosia.keel.api.res.*
import moe.lolosia.keel.api.scripts.Scripts
import moe.lolosia.keel.api.service.*
import moe.lolosia.keel.api.share.*
import moe.lolosia.keel.api.web.*
import moe.lolosia.keel.classpath.*

/**
 * 插件上下文的最小实现。
 *
 * 资源相关能力（[cacheDir] / [materialize] / [classpath]）经反向请求交给 Host；
 * 调度器目录见 [dispatchers]；其余尚未接入的能力访问时会直接报错。
 */
internal class PluginContextImpl(
    override val metadata: PluginMetadata,
    override val logger: PluginLogger,
    override val cacheDir: String,
    override val dataDir: String,
) : PluginContext {

    override val server: KeelServer by lazy {
        PluginServer(PluginConfig(host, ConfigScope.MAIN), PluginStorageImpl(host))
    }
    override val host: HostLink get() = HostLinkImpl
    override val http: WebClient get() = PluginWebClient
    override val callbacks: CallbackRegistry get() = error("回调尚未实现")
    override val publicApi: PublicApiDirectory get() = PublicApiObjects
    override val config: Config by lazy {
        PluginConfig(host, ConfigScope.PLUGIN)
    }
    override val classpath: Classpath by lazy { PluginClasspath() }
    override val routes: Routes get() = PluginRoutes
    override val ui: moe.lolosia.keel.api.ui.UiRegistry =
        moe.lolosia.keel.api.ui.PluginUiRegistry(metadata.id, host).also {
            moe.lolosia.keel.api.ui.PluginUiRuntime.router = it.router
        }
    override val scripts: Scripts get() = PluginScripts
    override val resources: ResourceMounts get() = PluginResources
    override val scheduler: Scheduler get() = WorkerScheduler
    override val dispatchers: KeelDispatchers get() = NativeDispatchers
    override val scope: CoroutineScope get() = WorkerScope

    /** 非 Worker 线程调用 [materialize] 时只告警一次。 */
    @Volatile
    private var warnedMaterialize = false

    /**
     * 物化资源。
     *
     * 不在 Worker 上时先用 [onWorker] 跳回 Worker 再发反向请求；这是同步 API 的兜底，
     * 高频路径应显式写成 `ctx.onWorker { ctx.materialize(...) }` 以便调用方自己决定调度。
     */
    override fun materialize(path: String): String {
        if (!PluginThreads.isWorker()) {
            if (!warnedMaterialize) {
                warnedMaterialize = true
                Log.warn(
                    "materialize 在非 Worker 线程被调用；已跳回 Worker 执行，建议显式用 ctx.onWorker",
                    tag = "Context",
                )
            }
            return runBlocking { onWorker { materializeOnWorker(path) } }
        }
        return materializeOnWorker(path)
    }

    private fun materializeOnWorker(path: String): String =
        ServiceWire.decode(
            MaterializeReply.serializer(),
            host.request(
                HostSubjects.MATERIALIZE,
                ServiceWire.encode(MaterializeRequest.serializer(), MaterializeRequest(path)),
            ),
        ).path
}
