package moe.lolosia.keel.api.worker

import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import moe.lolosia.keel.api.KeelServer
import moe.lolosia.keel.api.KeelDispatchers
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.PluginLogger
import moe.lolosia.keel.api.PluginMetadata
import moe.lolosia.keel.api.Scheduler
import moe.lolosia.keel.api.callback.CallbackRegistry
import moe.lolosia.keel.api.config.Config
import moe.lolosia.keel.api.config.ConfigScope
import moe.lolosia.keel.api.host.DataDirReply
import moe.lolosia.keel.api.host.HostLink
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.host.MaterializeReply
import moe.lolosia.keel.api.host.MaterializeRequest
import moe.lolosia.keel.api.res.ResourceMounts
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.PublicApiDirectory
import moe.lolosia.keel.api.share.SharedExport
import moe.lolosia.keel.api.share.SharedRef
import moe.lolosia.keel.api.web.Component
import moe.lolosia.keel.api.web.Context
import moe.lolosia.keel.api.web.HttpRequest
import moe.lolosia.keel.api.web.LocalContext
import moe.lolosia.keel.api.web.Routes
import moe.lolosia.keel.api.web.UserSnapshot
import moe.lolosia.keel.api.web.WebContext
import moe.lolosia.keel.api.web.WebRequestComponent
import moe.lolosia.keel.classpath.Classpath

/** JVM 调试运行时的插件上下文。 */
internal class JvmPluginContext(
    override val metadata: PluginMetadata,
    override val logger: PluginLogger,
    override val cacheDir: String,
    override val dataDir: String,
) : PluginContext {

    override val server: KeelServer by lazy {
        JvmServer(JvmConfig(host, ConfigScope.MAIN), JvmStorage(host))
    }

    override val host: HostLink get() = JvmHostLink

    override val http: moe.lolosia.keel.api.http.WebClient get() = JvmWebClient

    override val scripts: moe.lolosia.keel.api.scripts.Scripts get() = JvmScripts

    override val callbacks: CallbackRegistry get() = error("回调尚未在 JVM 调试运行时实现")

    override val publicApi: PublicApiDirectory get() = JvmPublicApi

    override val config: Config by lazy { JvmConfig(host, ConfigScope.PLUGIN) }

    override val classpath: Classpath by lazy { JvmClasspath() }

    override val routes: Routes get() = JvmRoutes

    override val ui: moe.lolosia.keel.api.ui.UiRegistry =
        moe.lolosia.keel.api.ui.PluginUiRegistry(metadata.id, host).also {
            moe.lolosia.keel.api.ui.PluginUiRuntime.router = it.router
        }

    override val resources: ResourceMounts get() = JvmResources

    override val scheduler: Scheduler get() = JvmScheduler

    override val dispatchers: KeelDispatchers get() = JvmDispatchers

    override val scope: CoroutineScope get() = JvmWorker.scope

    /**
     * 物化资源。
     *
     * JVM 调试回路的 Host 请求是线程安全的阻塞字节通道，任意插件线程都可以直接调用，
     * 不需要像 Native 那样重入事件泵。
     */
    override fun materialize(path: String): String =
        ServiceWire.decode(
            MaterializeReply.serializer(),
            host.request(
                HostSubjects.MATERIALIZE,
                ServiceWire.encode(MaterializeRequest.serializer(), MaterializeRequest(path)),
            ),
        ).path
}

/** 一次 HTTP 请求的本地上下文；WebSocket 会话上下文在它之上扩展。 */
internal open class JvmRequestContext(
    override val plugin: PluginContext,
    request: HttpRequest,
    pathParameters: Map<String, String>,
    user: UserSnapshot?,
) : LocalContext, WebContext, SharedExport {

    override val local: MutableMap<String, Any?> = mutableMapOf()

    private val componentMap = mutableMapOf<String, Component>()

    private var handleRef: SharedRef? = null

    init {
        val webRequest = JvmWebRequestComponent(request, pathParameters, user)
        webRequest.context = this
        componentMap[WebRequestComponent.TYPE_ID] = webRequest
    }

    override suspend fun components(): List<Component> = componentMap.values.toList()

    override suspend fun component(id: String): Component? = componentMap[id]

    override suspend fun addComponent(component: Component) {
        val id = component.id()
        val owner = component.context
        require(owner == null || owner === this) { "组件 $id 已挂载在其它 Context 上" }
        val previous = componentMap.put(id, component)
        if (previous != null && previous !== component) {
            previous.context = null
            releaseShared(previous)
        }
        component.context = this
        if (handleRef != null) shareJvmComponent(plugin.publicApi, component)
    }

    override suspend fun removeComponent(id: String): Component? {
        val removed = componentMap.remove(id) ?: return null
        removed.context = null
        releaseShared(removed)
        return removed
    }

    override suspend fun webRequest(): WebRequestComponent? =
        componentMap[WebRequestComponent.TYPE_ID] as? WebRequestComponent

    override suspend fun shareHandle(): SharedRef = sharedRef(plugin.publicApi)

    /**
     * 跨界登记入口：Context 第一次作为共享参数出现时，由 `handleOf` 自动调用。
     *
     * 先登记自身，再补登记已挂载的组件，保证 `components()` 的跨插件视图完整。
     */
    override fun sharedRef(directory: PublicApiDirectory): SharedRef {
        handleRef?.let { return it }
        val ref = directory.register(
            instance = this,
            key = moe.lolosia.keel.api.web.ContextKey,
            dispatcher = JvmContextDispatcher(this, directory),
            interfaces = listOf(moe.lolosia.keel.api.web.WEB_CONTEXT_TYPE_ID),
            singleton = false,
        )
        handleRef = ref
        componentMap.values.forEach { shareJvmComponent(directory, it) }
        return ref
    }

    private fun releaseShared(component: Component) {
        if (handleRef == null) return
        plugin.publicApi.release(component)
    }

    override suspend fun destroy() {
        val mounted = componentMap.values.toList().asReversed()
        componentMap.clear()
        mounted.forEach { it.context = null }
        var failure: Throwable? = null
        try {
            for (component in mounted) {
                try {
                    component.destroy()
                } catch (t: Throwable) {
                    if (failure == null) failure = t
                } finally {
                    releaseShared(component)
                }
            }
        } finally {
            handleRef?.let {
                plugin.publicApi.release(this)
                handleRef = null
            }
        }
        failure?.let { throw it }
    }
}

internal class JvmWebRequestComponent(
    private val requestData: HttpRequest,
    private val pathData: Map<String, String>,
    private val userData: UserSnapshot?,
) : WebRequestComponent {

    override var context: Context? = null

    override suspend fun id(): String = WebRequestComponent.TYPE_ID

    override suspend fun request(): HttpRequest = requestData

    override suspend fun pathParameters(): Map<String, String> = pathData

    override suspend fun user(): UserSnapshot? = userData
}
