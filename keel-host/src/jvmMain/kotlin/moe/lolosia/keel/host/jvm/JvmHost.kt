package moe.lolosia.keel.host.jvm

import moe.lolosia.keel.host.HttpOption
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.Volatile
import com.charleskorn.kaml.Yaml
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import moe.lolosia.keel.api.PluginMetadata
import moe.lolosia.keel.api.config.ConfigDocReply
import moe.lolosia.keel.api.config.ConfigReadReply
import moe.lolosia.keel.api.config.ConfigReadRequest
import moe.lolosia.keel.api.config.ConfigScope
import moe.lolosia.keel.api.config.ConfigWriteRequest
import moe.lolosia.keel.api.host.CacheDirReply
import moe.lolosia.keel.api.host.ClasspathOp
import moe.lolosia.keel.api.host.ClasspathReply
import moe.lolosia.keel.api.host.ClasspathRequest
import moe.lolosia.keel.api.host.ClasspathWire
import moe.lolosia.keel.api.host.DataDirReply
import moe.lolosia.keel.api.host.HostSeries
import moe.lolosia.keel.api.host.HostStatsSnapshot
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.host.HttpBodyRequest
import moe.lolosia.keel.api.host.HttpBodyWire
import moe.lolosia.keel.api.host.LogFetchRequest
import moe.lolosia.keel.api.host.LogGetReply
import moe.lolosia.keel.api.host.LogGetRequest
import moe.lolosia.keel.api.host.LogSubscribeReply
import moe.lolosia.keel.api.host.LogSubscribeRequest
import moe.lolosia.keel.api.host.LogUnsubscribeRequest
import moe.lolosia.keel.api.host.MaterializeReply
import moe.lolosia.keel.api.host.MaterializeRequest
import moe.lolosia.keel.api.host.PermissionCatalogReply
import moe.lolosia.keel.api.host.PluginListEntry
import moe.lolosia.keel.api.host.PluginListReply
import moe.lolosia.keel.api.host.SseBroadcastRequest
import moe.lolosia.keel.api.host.WsSendWire
import moe.lolosia.keel.api.ui.UiPageUnregisterRequest
import moe.lolosia.keel.api.ui.UiPagesReply
import moe.lolosia.keel.api.http.HttpFetchCloseRequest
import moe.lolosia.keel.api.http.HttpFetchOpenReply
import moe.lolosia.keel.api.http.HttpFetchPullRequest
import moe.lolosia.keel.api.http.HttpFetchRequest
import moe.lolosia.keel.api.http.HttpWsCloseRequest
import moe.lolosia.keel.api.http.HttpWsOpenReply
import moe.lolosia.keel.api.http.HttpWsOpenRequest
import moe.lolosia.keel.api.http.HttpWsPullRequest
import moe.lolosia.keel.api.http.HttpWsSendWire
import moe.lolosia.keel.api.log.LogFormat
import moe.lolosia.keel.api.log.LogLevel
import moe.lolosia.keel.api.log.LogLine
import moe.lolosia.keel.api.log.LogPage
import moe.lolosia.keel.api.log.LogRecordFormat
import moe.lolosia.keel.api.log.LogSiteCodec
import moe.lolosia.keel.api.log.LogTextFormat
import moe.lolosia.keel.api.messaging.Message
import moe.lolosia.keel.api.messaging.MessageWire
import moe.lolosia.keel.api.res.ResourceRegistration
import moe.lolosia.keel.api.scripts.ScriptLoadReply
import moe.lolosia.keel.api.scripts.ScriptLoadRequest
import moe.lolosia.keel.api.scripts.ScriptListReply
import moe.lolosia.keel.api.scripts.ScriptMiddlewareRequest
import moe.lolosia.keel.api.scripts.ScriptMiddlewareSpec
import moe.lolosia.keel.api.scripts.ScriptModuleRequest
import moe.lolosia.keel.api.scripts.ScriptUnloadRequest
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.PublicApiDeclareRequest
import moe.lolosia.keel.api.share.PublicApiType
import moe.lolosia.keel.api.share.SharedCall
import moe.lolosia.keel.api.share.SharedCreateCommand
import moe.lolosia.keel.api.share.SharedCreateReply
import moe.lolosia.keel.api.share.SharedCreateRequest
import moe.lolosia.keel.api.share.SharedHandleReply
import moe.lolosia.keel.api.share.SharedRef
import moe.lolosia.keel.api.share.SharedRegistration
import moe.lolosia.keel.api.share.SharedStreamPullRequest
import moe.lolosia.keel.api.share.SharedStreamRef
import moe.lolosia.keel.api.storage.StorageOp
import moe.lolosia.keel.api.storage.StorageReply
import moe.lolosia.keel.api.storage.StorageRequest
import moe.lolosia.keel.api.storage.StorageWire
import moe.lolosia.keel.api.web.HttpRequest
import moe.lolosia.keel.api.web.HttpRouteRequest
import moe.lolosia.keel.api.web.HttpRouteResponse
import moe.lolosia.keel.api.web.HttpStreamChunk
import moe.lolosia.keel.api.web.HttpStreamPull
import moe.lolosia.keel.api.web.HttpStreamWire
import moe.lolosia.keel.api.web.PermissionNode
import moe.lolosia.keel.api.web.RouteDescriptor
import moe.lolosia.keel.api.web.RouteRegistration
import moe.lolosia.keel.api.web.UserSnapshot
import moe.lolosia.keel.abi.jvm.KeelHostBridge
import moe.lolosia.keel.abi.jvm.KeelPluginRuntime
import moe.lolosia.keel.abi.jvm.KeelProtocol
import moe.lolosia.keel.abi.jvm.KeelScriptBridge
import moe.lolosia.keel.classpath.Classpath
import moe.lolosia.keel.classpath.EmptyClasspath
import moe.lolosia.keel.classpath.classpathFromDirectory
import moe.lolosia.keel.classpath.classpathFromZipFile
import moe.lolosia.keel.classpath.full.CompositeClasspath
import moe.lolosia.keel.host.HostDirs
import moe.lolosia.keel.host.JvmLogHub
import moe.lolosia.keel.host.LogArchive
import moe.lolosia.keel.host.currentTimeMillis
import moe.lolosia.keel.host.outbound.JvmHostOutbound
import moe.lolosia.keel.host.script.JvmScriptEngine
import moe.lolosia.keel.host.script.JvmScriptHost
import moe.lolosia.keel.host.sse.HostSse
import moe.lolosia.keel.host.ui.HostUiRegistry
import moe.lolosia.keel.ui.UiPage

private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = false
}

/** 插件配置与 Native 共用 YAML 格式。 */
private val yaml = Yaml.default

/** 开发 / jvm-debug 包的 `plugin.json`（JVM 只关心其中一部分字段）。 */
@Serializable
internal data class JvmManifest(
    val id: String,
    val name: String = "",
    val logTag: String? = null,
    val version: String = "",
    val entry: String = "",
    val mainClass: String? = null,
    val protocolVersion: Int = 1,
    val provides: List<String> = emptyList(),
    val requires: List<String> = emptyList(),
    val resources: String = "resources/",
    val description: String = "",
    val authors: List<String> = emptyList(),
    val color: String? = null,
    val rootRedirect: String? = null,
    val mounts: List<JvmMountSpec> = emptyList(),
    val scripts: JvmScriptManifest? = null,
    val http: Boolean = false,
) {
    val logName: String get() = logTag?.takeIf { it.isNotBlank() } ?: name.ifBlank { id }
}

/** `plugin.json.scripts`：插件内嵌脚本的默认装载声明。 */
@Serializable
internal data class JvmScriptManifest(
    val runtime: String = "lua",
    val defaults: List<JvmScriptDefault> = emptyList(),
)

/** 一条默认脚本声明；[entry] 相对插件资源根（如 `lua/audit.lua`）。 */
@Serializable
internal data class JvmScriptDefault(
    val name: String,
    val entry: String,
    val autoLoad: Boolean = true,
    val middleware: ScriptMiddlewareSpec? = null,
)

/** `plugin.json.mounts` 的一项；字段与 Native 的 `ResourceMountSpec` 对齐。 */
@Serializable
internal data class JvmMountSpec(
    val path: String = "",
    val kind: String = "files",
    val source: String = "classpath",
    val root: String = "",
    val index: String = "index.html",
    val spa: Boolean = false,
    val exclude: List<String> = emptyList(),
    val auth: String = "none",
    val permission: String? = null,
    val cacheControl: String = "no-cache",
)

internal class JvmLoadedPlugin(
    val moduleId: Long,
    val manifest: JvmManifest,
    val loader: ClassLoader,
    val classpath: Classpath,
    val cacheDir: String,
    val dataDir: String,
    /** 加载来源：开发清单目录或 `jvm-debug` jar；热重载按它重新读取。 */
    val source: File,
) {
    @Volatile
    private var runtime: KeelPluginRuntime? = null

    private val pendingEvents = mutableListOf<PendingEvent>()
    private val lock = Any()

    @Volatile
    var thread: Thread? = null

    val routes = CopyOnWriteArrayList<RouteDescriptor>()
    val permissions = CopyOnWriteArrayList<PermissionNode>()
    val mounts = CopyOnWriteArrayList<ResourceRegistration>()

    private class PendingEvent(
        val type: Int,
        val subject: Long,
        val correlation: Long,
        val status: Int,
        val source: Long,
        val payload: ByteArray,
    )

    /**
     * 初始化完成前先把入站事件缓存下来。
     *
     * 插件可能在自己的 `onEnable` 里发起跨插件调用；Host 反向投递时 Worker 仍在初始化，
     * 这时不能丢事件，等 [attach] 后再按序补发。
     */
    fun attach(runtime: KeelPluginRuntime) {
        val queued: List<PendingEvent>
        synchronized(lock) {
            this.runtime = runtime
            queued = pendingEvents.toList()
            pendingEvents.clear()
        }
        queued.forEach { event ->
            runtime.deliver(event.type, event.subject, event.correlation, event.status, event.source, event.payload)
        }
    }

    fun deliver(type: Int, subject: Long, correlation: Long, status: Int, source: Long, payload: ByteArray) {
        val runtime = synchronized(lock) {
            val current = this.runtime
            if (current == null) {
                pendingEvents += PendingEvent(type, subject, correlation, status, source, payload)
            }
            current
        }
        runtime?.deliver(type, subject, correlation, status, source, payload)
    }

    fun shutdown() {
        runtime?.shutdown()
    }

    fun metadata(): PluginMetadata = PluginMetadata(
        id = manifest.id,
        name = manifest.name,
        version = manifest.version,
        entry = manifest.entry,
        description = manifest.description,
        authors = manifest.authors,
        color = manifest.color,
    )
}

private class SharedEntry(
    val owner: Long,
    val types: Set<String>,
    val overrides: Set<String>,
)

/**
 * JVM 调试 Host。
 *
 * 负责插件发现 / ClassLoader、Host 服务（配置 / 存储 / 资源 / 公开对象路由）以及
 * Ktor HTTP 入口。所有与插件的数据交换都只经过 `KeelHostBridge` 与 `KeelPluginRuntime`。
 */
internal class JvmHost(private val dirs: HostDirs) {

    /** 脚本生命周期表；引擎实例经 [KeelScriptBridge] 暴露给插件。 */
    internal val scripts = JvmScriptHost(this)

    /** 内置能力：`lua` 恒有，`database` 取决于 JDBC 能力是否装好。 */
    private val databaseAvailable: Boolean = JvmDatabaseCapability.install(dirs)

    init {
        // JVM 内嵌 Lua：插件与 Host 共享同一个引擎对象
        KeelScriptBridge.provider = JvmScriptEngine
        scripts.start()
        // 日志唤醒：日志写入只置标记，后台线程每轮为每个订阅投一条无载荷 LOG_WAKE
        JvmLogHub.start(::deliverLogWake)
    }

    val plugins = ConcurrentHashMap<Long, JvmLoadedPlugin>()
    private val byManifestId = ConcurrentHashMap<String, JvmLoadedPlugin>()

    private val pending = ConcurrentHashMap<Long, CompletableFuture<ByteArray>>()
    private val correlation = AtomicLong(1)
    private val nextModuleId = AtomicLong(1)
    private val nextHandle = AtomicLong(1000)
    private val nextLoadSeq = AtomicLong(1)

    private class Declaration(val pluginId: Long, val hasBase: Boolean)

    private val declarations = ConcurrentHashMap<String, Declaration>()
    private val singletons = ConcurrentHashMap<String, Long>()
    private val shared = ConcurrentHashMap<Long, SharedEntry>()

    private val hostClasspath: Classpath = runCatching { classpathFromDirectory(File(".").absolutePath) }
        .getOrElse { EmptyClasspath }

    /** WebSocket 会话表；握手后由 Ktor 路由转进来。 */
    val webSockets = JvmWebSockets(this)

    /** 认证 / 授权中间件；SPI 由插件的 `plugin.json.provides` 声明。 */
    val auth = JvmAuth(this)

    /** 站点与静态资源挂载表；HTTP 路由未命中时兜底。 */
    val sites = JvmSites(this)

    fun loadAll(root: File) {
        val entries = root.listFiles()?.sortedBy { it.name }.orEmpty()
        val candidates = mutableListOf<JvmCandidate>()
        for (entry in entries) {
            try {
                val candidate = when {
                    entry.isDirectory -> readDirectory(entry)
                    entry.name.endsWith(".jar") -> readJar(entry)
                    entry.name.endsWith(".keel") -> {
                        warn("JVM 调试 Host 不加载 .keel（${entry.name}），请使用 jvm-debug jar")
                        null
                    }

                    else -> null
                }
                if (candidate != null) candidates += candidate
            } catch (t: Throwable) {
                error("插件清单读取失败：${entry.name}：${t.message}")
                t.printStackTrace()
            }
        }

        val unique = mutableListOf<JvmCandidate>()
        for (candidate in candidates) {
            if (unique.any { it.manifest.id == candidate.manifest.id }) {
                warn("忽略重复插件 id=${candidate.manifest.id}")
                continue
            }
            unique += candidate
        }

        // 与 Native 一致：按 requires 拓扑启动，被依赖的插件先进入 onEnable。
        // 能力名（lua / database）不参与排序；缺依赖的插件跳过并记录。
        for (candidate in orderByRequires(unique)) {
            val missing = missingRequires(candidate.manifest)
            if (missing.isNotEmpty()) {
                val caps = capabilities()
                error(
                    "插件 ${candidate.manifest.id} 缺少依赖 " +
                        missing.joinToString { name ->
                            if (name in caps) "$name（能力未就绪）" else "$name（插件未启用）"
                        } + "，已跳过",
                )
                continue
            }
            try {
                loadPlugin(candidate)
            } catch (t: Throwable) {
                error("插件加载失败：${candidate.source.name}：${t.message}")
                t.printStackTrace()
            }
        }
        info("已加载 ${plugins.size} 个插件：${plugins.values.joinToString { it.manifest.id }}")
    }

    /** 扫描阶段读到的插件清单；真正的加载 / 启动在 [loadPlugin]。 */
    private class JvmCandidate(
        val manifest: JvmManifest,
        val urls: Array<URL>,
        val classpath: Classpath,
        val source: File,
    )

    private fun capabilities(): Map<String, Boolean> = mapOf(
        "lua" to true,
        "database" to databaseAvailable,
    )

    /**
     * `requires` 里未满足的依赖。
     *
     * 名字先按内置能力解释（`lua` 恒有、`database` 取决于 JDBC），否则当作插件 id（必须已启用）。
     */
    private fun missingRequires(manifest: JvmManifest): List<String> {
        val caps = capabilities()
        return manifest.requires.filter { name ->
            val capability = caps[name]
            if (capability != null) !capability else !byManifestId.containsKey(name)
        }
    }

    /**
     * 按 `requires` 拓扑排序；只把「需要另一个候选插件」的条目当作依赖边，
     * 能力名不参与排序。成环时保留原顺序，让加载阶段报缺失依赖。
     */
    private fun orderByRequires(all: List<JvmCandidate>): List<JvmCandidate> {
        val byId = all.associateBy { it.manifest.id }
        val placed = mutableSetOf<String>()
        val ordered = mutableListOf<JvmCandidate>()
        val remaining = all.toMutableList()

        while (remaining.isNotEmpty()) {
            val ready = remaining.filter { entry ->
                entry.manifest.requires.none { it in byId && it !in placed && it != entry.manifest.id }
            }
            if (ready.isEmpty()) {
                warn("插件依赖成环：${remaining.joinToString { it.manifest.id }}")
                ordered += remaining
                break
            }
            ready.forEach {
                placed += it.manifest.id
                ordered += it
            }
            remaining.removeAll(ready)
        }
        return ordered
    }

    private fun readDirectory(dir: File): JvmCandidate? {
        val manifestFile = File(dir, "plugin.json")
        if (!manifestFile.isFile) return null
        val manifest = json.decodeFromString<JvmManifest>(manifestFile.readText())
        val classpathFile = File(dir, "classpath.txt")
        val entries = if (classpathFile.isFile) {
            classpathFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }.map(::File)
        } else {
            emptyList()
        }
        val urls = entries.map { it.toURI().toURL() }.toTypedArray()
        val classpath = buildClasspath(entries, manifest)
        return JvmCandidate(manifest, urls, classpath, dir)
    }

    private fun readJar(jar: File): JvmCandidate? {
        val manifestText = runCatching {
            java.util.zip.ZipFile(jar).use { zip ->
                val entry = zip.getEntry("plugin.json") ?: return@use null
                zip.getInputStream(entry).use { it.readBytes().decodeToString() }
            }
        }.getOrNull() ?: return null
        val manifest = json.decodeFromString<JvmManifest>(manifestText)
        val urls = arrayOf<URL>(jar.toURI().toURL())
        val classpath = runCatching {
            classpathFromZipFile(jar.absolutePath, manifest.resources)
        }.getOrElse { EmptyClasspath }
        return JvmCandidate(manifest, urls, classpath, jar)
    }

    private fun buildClasspath(entries: List<File>, manifest: JvmManifest): Classpath {
        var cp: Classpath = EmptyClasspath
        for (entry in entries) {
            val next = runCatching {
                if (entry.isDirectory) classpathFromDirectory(entry.absolutePath)
                else classpathFromZipFile(entry.absolutePath, if (entry.name.endsWith(".jar")) manifest.resources else "")
            }.getOrElse { continue }
            cp = if (cp === EmptyClasspath) next else CompositeClasspath(next, cp)
        }
        return cp
    }

    private fun loadPlugin(candidate: JvmCandidate) {
        val manifest = candidate.manifest
        val urls = candidate.urls
        val classpath = candidate.classpath
        val source = candidate.source
        if (byManifestId.containsKey(manifest.id)) {
            warn("忽略重复插件 id=${manifest.id}")
            return
        }
        val moduleId = nextModuleId.getAndIncrement()
        val loadSeq = nextLoadSeq.getAndIncrement()
        val cacheDir = File(dirs.cacheRoot, "plugins/${manifest.id}/$loadSeq").apply { mkdirs() }
        val dataDir = File(dirs.dataRoot, "data/${manifest.id}").apply { mkdirs() }

        val parent = KeelHostBridge::class.java.classLoader
        val loader = JvmPluginClassLoader(urls, parent)
        val plugin = JvmLoadedPlugin(
            moduleId = moduleId,
            manifest = manifest,
            loader = loader,
            classpath = classpath,
            cacheDir = cacheDir.absolutePath,
            dataDir = dataDir.absolutePath,
            source = source,
        )
        val bridge = JvmHostBridgeImpl(moduleId, this)

        val mainClass = manifest.mainClass?.takeIf { it.isNotBlank() }
            ?: manifest.entry.takeIf { it.contains('.') }
            ?: error("插件 ${manifest.id} 缺少 mainClass，无法在 JVM 上加载")

        val routesObject = loadObject("$mainClass".substringBeforeLast('.') + ".KeelPluginRoutes", loader)
        val publicApiObject = loadObject("$mainClass".substringBeforeLast('.') + ".KeelPluginPublicApi", loader)
        val injectorObject = loadObject("$mainClass".substringBeforeLast('.') + ".KeelPluginInjector", loader)

        // 先登记再启动：`enterJvm` 初始化期间就会反向请求 Host（元信息 / 目录 / 配置）
        plugins[moduleId] = plugin
        byManifestId[manifest.id] = plugin
        sites.registerDeclarative(plugin)
        // 默认脚本必须在插件 onEnable 之前装载，中间件才能在首个请求前生效
        runCatching { scripts.prepare(plugin) }
            .onFailure { warn("插件 ${manifest.id} 的脚本准备失败：${it.message}") }

        val started = CompletableFuture<KeelPluginRuntime>()
        val thread = Thread({
            try {
                val workerClass = Class.forName(
                    "moe.lolosia.keel.api.worker.JvmPluginWorker",
                    true,
                    loader,
                )
                val method = workerClass.getMethod(
                    "enterJvm",
                    KeelHostBridge::class.java,
                    String::class.java,
                    Any::class.java,
                    Any::class.java,
                    Any::class.java,
                )
                val runtime = method.invoke(
                    null,
                    bridge,
                    mainClass,
                    routesObject,
                    publicApiObject,
                    injectorObject,
                ) as KeelPluginRuntime
                started.complete(runtime)
                runtime.awaitTermination()
            } catch (t: Throwable) {
                started.completeExceptionally(t)
                warn("插件 ${manifest.id} 运行时退出：${t.message}")
            }
        }, "keel-plugin-${manifest.id}")
        thread.contextClassLoader = loader
        thread.start()

        val runtime = started.get(30, TimeUnit.SECONDS)
        plugin.attach(runtime)
        plugin.thread = thread
        info("已启动插件 ${manifest.id}（module=$moduleId，main=$mainClass）")
    }

    private fun loadObject(name: String, loader: ClassLoader): Any? =
        runCatching {
            val clazz = Class.forName(name, true, loader)
            clazz.getField("INSTANCE").get(null)
        }.getOrNull()

    /**
     * 整包热重载：丢弃插件 ClassLoader，按原来源（开发目录 / jar）重新加载。
     *
     * 只用于调试回路：插件静态状态会丢，`moduleId` 会变，跨插件共享句柄随之失效。
     * 新代码需要先用 `gradlew -p <plugin> classes`（或 IDE 编译）落到 classpath 里。
     */
    fun reloadPlugin(id: String): Boolean {
        val plugin = byManifestId[id] ?: run {
            warn("插件不存在：$id")
            return false
        }
        val source = plugin.source
        info("重新加载插件 $id（来源 ${source.name}）")
        unloadPlugin(plugin)
        return try {
            val candidate = (if (source.isDirectory) readDirectory(source) else readJar(source))
                ?: throw IllegalStateException("插件清单不存在：${source.name}")
            val missing = missingRequires(candidate.manifest)
            if (missing.isNotEmpty()) {
                error("插件 $id 重新加载失败：缺少依赖 ${missing.joinToString()}，已跳过")
                return false
            }
            loadPlugin(candidate)
            true
        } catch (t: Throwable) {
            error("插件 $id 重新加载失败：${t.message}")
            t.printStackTrace()
            false
        }
    }

    /** 卸载单个插件：先停运行时与外部会话，再摘掉 Host 侧登记与 ClassLoader。 */
    private fun unloadPlugin(plugin: JvmLoadedPlugin) {
        val moduleId = plugin.moduleId
        scripts.unloadOwner(moduleId, plugin.manifest.id)
        JvmHostOutbound.cancelPlugin(moduleId)
        JvmLogHub.dropPlugin(moduleId)
        webSockets.closeAll(moduleId)
        sites.removePlugin(moduleId)
        runCatching { plugin.shutdown() }
            .onFailure { warn("插件 ${plugin.manifest.id} 停止失败：${it.message}") }
        plugin.thread?.let { thread ->
            thread.join(3_000)
            if (thread.isAlive) warn("插件 ${plugin.manifest.id} 未在 3s 内退出，继续卸载")
        }

        plugins.remove(moduleId)
        byManifestId.remove(plugin.manifest.id, plugin)
        HostUiRegistry.clearPlugin(plugin.manifest.id)
        val handles = shared.filterValues { it.owner == moduleId }.keys.toSet()
        handles.forEach { shared.remove(it) }
        singletons.entries.removeIf { it.value in handles }
        declarations.entries.removeIf { it.value.pluginId == moduleId }
        // 认证 / 授权缓存里可能还留着旧 moduleId，重载后必须让它重新问新实例
        auth.invalidate()

        runCatching { (plugin.loader as? java.io.Closeable)?.close() }
            .onFailure { warn("插件 ${plugin.manifest.id} ClassLoader 关闭失败：${it.message}") }
        info("插件 ${plugin.manifest.id} 已卸载（module=$moduleId）")
    }

    // —— Host → 插件 ——

    fun requestPlugin(pluginId: Long, subject: Long, payload: ByteArray, timeoutMs: Long = 15_000): ByteArray {
        val plugin = plugins[pluginId] ?: throw IllegalStateException("插件 $pluginId 不在线")
        val corr = correlation.getAndIncrement()
        val future = CompletableFuture<ByteArray>()
        pending[corr] = future
        plugin.deliver(KeelProtocol.EVENT_COMMAND, subject, corr, KeelProtocol.STATUS_OK, 0, payload)
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            pending.remove(corr)
        }
    }

    fun deliverOneWay(pluginId: Long, subject: Long, payload: ByteArray) {
        plugins[pluginId]?.deliver(
            KeelProtocol.EVENT_COMMAND,
            subject,
            0,
            KeelProtocol.STATUS_OK,
            0,
            payload,
        )
    }

    /**
     * 日志订阅唤醒：无载荷，`correlation` 是订阅 id。
     *
     * @return false 表示插件已离线，订阅应被丢弃
     */
    private fun deliverLogWake(pluginId: Long, subscriptionId: Long): Boolean {
        val plugin = plugins[pluginId] ?: return false
        plugin.deliver(
            KeelProtocol.EVENT_COMMAND,
            KeelProtocol.SUBJECT_LOG_WAKE,
            subscriptionId,
            KeelProtocol.STATUS_OK,
            0,
            ByteArray(0),
        )
        return true
    }

    // —— KeelHostBridge 回调 ——

    fun onRespond(correlation: Long, payload: ByteArray) {
        pending.remove(correlation)?.complete(payload)
    }

    fun onFail(correlation: Long, code: Int, message: String) {
        pending.remove(correlation)?.completeExceptionally(IllegalStateException(message))
    }

    fun onPost(pluginId: Long, type: Int, subject: Long, payload: ByteArray) {
        val plugin = plugins[pluginId] ?: return
        when (type) {
            KeelProtocol.EVENT_LOG -> onPluginLog(plugin, subject.toInt(), payload)
            KeelProtocol.EVENT_COMMAND -> onPluginNotification(plugin, subject, payload)
            else -> Unit
        }
    }

    private fun onPluginLog(plugin: JvmLoadedPlugin, levelOrdinal: Int, payload: ByteArray) {
        val text = payload.decodeToString()
        val decoded = LogSiteCodec.decode(text)
        val module = decoded?.module ?: plugin.manifest.logName
        val message = decoded?.message ?: text
        val level = LogLevel.entries.getOrElse(levelOrdinal) { LogLevel.INFO }
        LogArchive.append(
            level = level,
            module = module,
            site = decoded?.site,
            source = null,
            moduleAnsi = null,
            sourceAnsi = null,
            message = message,
            error = null,
        )
        println("[$module] $message")
    }

    private fun onPluginNotification(plugin: JvmLoadedPlugin, subject: Long, payload: ByteArray) {
        when (subject) {
            KeelProtocol.SUBJECT_ROUTE_REGISTER -> {
                val registration = runCatching {
                    json.decodeFromString<RouteRegistration>(payload.decodeToString())
                }.getOrElse {
                    warn("路由注册解析失败：${it.message}")
                    return
                }
                plugin.routes.clear()
                plugin.routes.addAll(registration.routes)
                plugin.permissions.clear()
                plugin.permissions.addAll(registration.permissions)
                info("插件 ${plugin.manifest.id} 注册了 ${registration.routes.size} 条路由")
            }

            HostSubjects.RESOURCE_REGISTER -> {
                runCatching {
                    ServiceWire.decode(ResourceRegistration.serializer(), payload)
                }.onSuccess { sites.registerProgrammatic(plugin, it) }
            }

            HostSubjects.MESSAGE_POST -> {
                val message = runCatching { MessageWire.decode(payload) }.getOrNull() ?: return
                val target = byManifestId[message.target] ?: return
                deliverOneWay(
                    target.moduleId,
                    KeelProtocol.SUBJECT_MESSAGE,
                    MessageWire.encode(message.copy(source = plugin.manifest.id)),
                )
            }

            HostSubjects.LOG_UNSUBSCRIBE -> {
                // 插件侧退订是单向通知（correlation=0），与 Native 的 postToHost 一致
                runCatching { ServiceWire.decode(LogUnsubscribeRequest.serializer(), payload) }
                    .onSuccess { JvmLogHub.unsubscribe(it.subscriptionId) }
            }

            HostSubjects.UI_PAGE_REGISTER -> {
                runCatching { ServiceWire.decode(UiPage.serializer(), payload) }
                    .onSuccess { HostUiRegistry.register(plugin.manifest.id, it) }
            }

            HostSubjects.UI_PAGE_UNREGISTER -> {
                runCatching { ServiceWire.decode(UiPageUnregisterRequest.serializer(), payload) }
                    .onSuccess { HostUiRegistry.unregister(plugin.manifest.id, it.pageId) }
            }

            else -> Unit
        }
    }

    /**
     * 脚本 outbox 的一条消息：按 manifest id 解析收发双方后转成插件事件。
     *
     * `target = "owner"` 在 [JvmScriptHost] 里已经解析成 owner 自己的 id。
     */
    fun postScriptMessage(source: String, target: String, channel: String, payload: ByteArray) {
        if (!byManifestId.containsKey(source)) {
            warn("脚本消息的来源插件不可用：$source")
            return
        }
        val receiver = byManifestId[target] ?: run {
            warn("脚本消息的目标插件不可用：$target")
            return
        }
        deliverOneWay(
            receiver.moduleId,
            KeelProtocol.SUBJECT_MESSAGE,
            MessageWire.encode(
                Message(
                    target = receiver.manifest.id,
                    channel = channel,
                    payload = payload,
                    source = source,
                ),
            ),
        )
    }

    /** 脚本文本日志走 Host 日志归档；level 与 Native 的 0..4 一致。 */
    fun scriptLog(owner: String, level: Int, message: String) {
        LogArchive.append(
            level = LogLevel.entries.getOrElse(level) { LogLevel.INFO },
            module = "Script",
            site = null,
            source = owner,
            moduleAnsi = null,
            sourceAnsi = null,
            message = message,
            error = null,
        )
        println("[Script][$owner] $message")
    }

    fun onRequest(pluginId: Long, subject: Long, payload: ByteArray): ByteArray {
        val plugin = plugins[pluginId] ?: throw IllegalStateException("插件 $pluginId 不在线")
        return when (subject) {
            HostSubjects.PLUGIN_INFO -> ServiceWire.encode(
                PluginMetadata.serializer(),
                plugin.metadata(),
            )

            HostSubjects.CACHE_DIR -> ServiceWire.encode(
                CacheDirReply.serializer(),
                CacheDirReply(plugin.cacheDir),
            )

            HostSubjects.DATA_DIR -> ServiceWire.encode(
                DataDirReply.serializer(),
                DataDirReply(plugin.dataDir),
            )

            HostSubjects.PLUGIN_LIST -> ServiceWire.encode(
                PluginListReply.serializer(),
                PluginListReply(
                    plugins.values.sortedBy { it.manifest.id }.map { loaded ->
                        PluginListEntry(
                            id = loaded.manifest.id,
                            name = loaded.manifest.name,
                            version = loaded.manifest.version,
                            provides = loaded.manifest.provides,
                            requires = loaded.manifest.requires,
                        )
                    },
                ),
            )

            HostSubjects.CONFIG_READ -> readConfig(plugin, payload)
            HostSubjects.CONFIG_WRITE -> writeConfig(plugin, payload)
            HostSubjects.STORAGE -> storage(plugin, payload)
            HostSubjects.CLASSPATH -> classpath(plugin, payload)
            HostSubjects.MATERIALIZE -> materialize(plugin, payload)
            HostSubjects.HTTP_BODY -> {
                val request = ServiceWire.decode(HttpBodyRequest.serializer(), payload)
                val chunk = JvmRequestBodies.read(pluginId, request.streamId)
                HttpBodyWire.encode(chunk.bytes, chunk.eof, chunk.pending)
            }
            HostSubjects.UI_PAGES_LIST -> ServiceWire.encode(
                UiPagesReply.serializer(),
                UiPagesReply(HostUiRegistry.snapshot()),
            )

            HostSubjects.PERMISSION_CATALOG -> ServiceWire.encode(
                PermissionCatalogReply.serializer(),
                PermissionCatalogReply(plugins.values.flatMap { it.permissions }),
            )

            HostSubjects.DEBUG_MODULE -> plugin.manifest.id.encodeToByteArray()

            HostSubjects.STATS_SNAPSHOT -> ServiceWire.encode(
                HostStatsSnapshot.serializer(),
                JvmMetrics.snapshot(),
            )

            // JVM 回路没有环形采样器：返回空序列，字段语义与 Native 一致（空 = 无采样）
            HostSubjects.STATS_SERIES -> ServiceWire.encode(
                HostSeries.serializer(),
                HostSeries(stepSeconds = 2),
            )

            HostSubjects.LOG_FETCH -> {
                val request = ServiceWire.decode(LogFetchRequest.serializer(), payload)
                if (!JvmLogHub.owns(pluginId, request.subscriptionId)) {
                    throw IllegalArgumentException(
                        "日志订阅 ${request.subscriptionId} 不属于插件 $pluginId",
                    )
                }
                ServiceWire.encode(LogPage.serializer(), logPage(request))
            }

            HostSubjects.LOG_GET -> {
                val request = ServiceWire.decode(LogGetRequest.serializer(), payload)
                ServiceWire.encode(LogGetReply.serializer(), LogGetReply(LogArchive.get(request.id)))
            }

            HostSubjects.LOG_SUBSCRIBE -> {
                val request = ServiceWire.decode(LogSubscribeRequest.serializer(), payload)
                ServiceWire.encode(
                    LogSubscribeReply.serializer(),
                    JvmLogHub.subscribe(pluginId, request.startId),
                )
            }

            HostSubjects.LOG_UNSUBSCRIBE -> {
                val request = ServiceWire.decode(LogUnsubscribeRequest.serializer(), payload)
                JvmLogHub.unsubscribe(request.subscriptionId)
                ByteArray(0)
            }

            HostSubjects.AUTH_INVALIDATE,
            HostSubjects.AUTHZ_INVALIDATE,
            HostSubjects.CONSOLE_INPUT,
            -> ByteArray(0)

            HostSubjects.SSE_BROADCAST -> {
                val request = ServiceWire.decode(SseBroadcastRequest.serializer(), payload)
                // 授权判定可能反向请求授权插件，必须离开当前线程，否则会自己等自己
                HostSse.broadcastAsync(
                    event = request.event,
                    data = request.data,
                    toUserId = request.userId,
                ) { userId ->
                    val permission = request.permission
                    permission == null || auth.authorize(userId, listOf(permission))
                }
                ByteArray(0)
            }

            HostSubjects.PUBLIC_API_DECLARE -> {
                val request = ServiceWire.decode(PublicApiDeclareRequest.serializer(), payload)
                request.types.forEach {
                    declarations[it.typeId] = Declaration(pluginId, hasBase = it.hasBase)
                }
                ByteArray(0)
            }

            HostSubjects.PUBLIC_API_REGISTER -> registerShared(pluginId, payload)
            HostSubjects.PUBLIC_API_SINGLETON -> {
                val typeId = payload.decodeToString()
                val handle = singletons[typeId]
                    ?: throw IllegalStateException("类型 $typeId 没有登记单例")
                ServiceWire.encode(SharedHandleReply.serializer(), SharedHandleReply(handle))
            }

            HostSubjects.PUBLIC_API_RELEASE -> {
                val ref = ServiceWire.decode(SharedRef.serializer(), payload)
                shared.remove(ref.handle)?.let { entry ->
                    if (entry.owner == pluginId) {
                        singletons.entries.removeAll { it.value == ref.handle }
                    }
                }
                ByteArray(0)
            }

            HostSubjects.PUBLIC_API_CREATE -> createShared(pluginId, payload)
            HostSubjects.SHARED_CALL -> sharedCall(pluginId, payload)
            HostSubjects.SHARED_STREAM_PULL -> forwardToOwner(payload, HostSubjects.SHARED_STREAM_PULL)
            HostSubjects.SHARED_STREAM_CLOSE -> forwardToOwner(payload, HostSubjects.SHARED_STREAM_CLOSE)
            HostSubjects.WS_SEND -> {
                webSockets.send(WsSendWire.decode(payload))
                ByteArray(0)
            }

            // ——— 出站 HTTP / WebSocket（ctx.http） ———

            HostSubjects.HTTP_FETCH_OPEN -> {
                val request = ServiceWire.decode(HttpFetchRequest.serializer(), payload)
                ServiceWire.encode(
                    HttpFetchOpenReply.serializer(),
                    HttpFetchOpenReply(JvmHostOutbound.openFetch(pluginId, request)),
                )
            }

            HostSubjects.HTTP_FETCH_PULL -> {
                val request = ServiceWire.decode(HttpFetchPullRequest.serializer(), payload)
                JvmHostOutbound.pullFetch(pluginId, request.streamId)
            }

            HostSubjects.HTTP_FETCH_CLOSE -> {
                val request = ServiceWire.decode(HttpFetchCloseRequest.serializer(), payload)
                JvmHostOutbound.closeFetch(pluginId, request.streamId)
                ByteArray(0)
            }

            HostSubjects.HTTP_UPLOAD_PUSH -> JvmHostOutbound.pushUpload(pluginId, payload)

            HostSubjects.HTTP_WS_OPEN -> {
                val request = ServiceWire.decode(HttpWsOpenRequest.serializer(), payload)
                ServiceWire.encode(
                    HttpWsOpenReply.serializer(),
                    HttpWsOpenReply(JvmHostOutbound.openWs(pluginId, request)),
                )
            }

            HostSubjects.HTTP_WS_PULL -> {
                val request = ServiceWire.decode(HttpWsPullRequest.serializer(), payload)
                JvmHostOutbound.pullWs(pluginId, request.streamId)
            }

            HostSubjects.HTTP_WS_SEND -> {
                JvmHostOutbound.sendWs(pluginId, HttpWsSendWire.decode(payload))
                ByteArray(0)
            }

            HostSubjects.HTTP_WS_CLOSE -> {
                val request = ServiceWire.decode(HttpWsCloseRequest.serializer(), payload)
                JvmHostOutbound.closeWs(pluginId, request)
                ByteArray(0)
            }

            HostSubjects.MESSAGE_REQUEST -> messageRequest(plugin, payload)
            HostSubjects.MESSAGE_POST -> {
                onPluginNotification(plugin, HostSubjects.MESSAGE_POST, payload)
                ByteArray(0)
            }

            // ——— 内嵌脚本（ctx.scripts） ———

            HostSubjects.SCRIPT_LOAD -> {
                val request = ServiceWire.decode(ScriptLoadRequest.serializer(), payload)
                ServiceWire.encode(
                    ScriptLoadReply.serializer(),
                    scripts.load(pluginId, plugin.manifest.id, request),
                )
            }

            HostSubjects.SCRIPT_LOAD_MODULE -> {
                scripts.loadModule(
                    plugin.manifest.id,
                    ServiceWire.decode(ScriptModuleRequest.serializer(), payload),
                )
                ByteArray(0)
            }

            HostSubjects.SCRIPT_LIST -> ServiceWire.encode(
                ScriptListReply.serializer(),
                scripts.list(pluginId, plugin.manifest.id),
            )

            HostSubjects.SCRIPT_UNLOAD -> {
                val request = ServiceWire.decode(ScriptUnloadRequest.serializer(), payload)
                scripts.unload(pluginId, plugin.manifest.id, request.handle)
                ByteArray(0)
            }

            HostSubjects.SCRIPT_MIDDLEWARE_REGISTER -> {
                val request = ServiceWire.decode(ScriptMiddlewareRequest.serializer(), payload)
                scripts.registerMiddleware(
                    pluginId = pluginId,
                    owner = plugin.manifest.id,
                    handle = request.handle,
                    spec = request.spec ?: throw IllegalArgumentException("缺少中间件声明"),
                )
                ByteArray(0)
            }

            HostSubjects.SCRIPT_MIDDLEWARE_UNREGISTER -> {
                val request = ServiceWire.decode(ScriptMiddlewareRequest.serializer(), payload)
                scripts.unregisterMiddleware(pluginId, request.handle)
                ByteArray(0)
            }

            else -> throw IllegalArgumentException("JVM Host 没有 subject=$subject 的处理器")
        }
    }

    /**
     * 日志分页：RAW 直接给结构化记录，PLAIN / ANSI 渲染成文本行。
     *
     * 与 Native Host 的 `LOG_FETCH` 语义一致：`nextId` 是本页之后的游标。
     */
    private fun logPage(request: LogFetchRequest): LogPage {
        val records = LogArchive.page(request.cursor, request.maxEntries.coerceAtLeast(1))
        val next = records.lastOrNull()?.id?.plus(1) ?: LogArchive.nextId()
        val textFormat = if (request.format == LogFormat.ANSI) LogTextFormat.ANSI else LogTextFormat.PLAIN
        return LogPage(
            firstId = LogArchive.firstId(),
            nextId = next,
            records = if (request.format == LogFormat.RAW) records else emptyList(),
            lines = if (request.format == LogFormat.RAW) {
                emptyList()
            } else {
                records.map { LogLine(it.id, LogRecordFormat.render(it, textFormat)) }
            },
        )
    }

    // —— 配置 / 存储 / 资源 ——

    private fun configFile(plugin: JvmLoadedPlugin, scope: ConfigScope): File =
        when (scope) {
            ConfigScope.MAIN -> File(dirs.dataRoot, "application.yaml")
            ConfigScope.PLUGIN -> File(dirs.dataRoot, "config/plugins/${plugin.manifest.id}.yaml")
        }

    private fun readConfig(plugin: JvmLoadedPlugin, payload: ByteArray): ByteArray {
        val request = ServiceWire.decode(ConfigReadRequest.serializer(), payload)
        val file = configFile(plugin, request.scope)
        val root: JsonElement = if (file.isFile) {
            parseConfig(file.readText())
        } else if (request.scope == ConfigScope.MAIN) {
            // 与 Native 的 application.yaml 默认值对齐，避免调试时缺少 server.name
            JsonObject(
                mapOf(
                    "server" to JsonObject(
                        mapOf(
                            "name" to JsonPrimitive("keel"),
                            "port" to JsonPrimitive(7191),
                        ),
                    ),
                ),
            )
        } else {
            JsonObject(emptyMap())
        }
        val node = navigate(root, request.path)
        val reply = if (node == null) ConfigReadReply(false, null) else ConfigReadReply(true, node.toString())
        return ServiceWire.encode(ConfigReadReply.serializer(), reply)
    }

    private fun writeConfig(plugin: JvmLoadedPlugin, payload: ByteArray): ByteArray {
        val request = ServiceWire.decode(ConfigWriteRequest.serializer(), payload)
        val file = configFile(plugin, request.scope)
        val current: JsonObject = if (file.isFile) {
            parseConfig(file.readText()) as? JsonObject ?: JsonObject(emptyMap())
        } else {
            JsonObject(emptyMap())
        }
        val value = json.parseToJsonElement(request.value)
        val merged = if (request.path.isBlank()) {
            value as? JsonObject ?: current
        } else {
            setAt(current, request.path.split('.').filter { it.isNotEmpty() }, value)
        }
        file.parentFile?.mkdirs()
        file.writeText(renderConfig(merged))
        return ServiceWire.encode(ConfigDocReply.serializer(), ConfigDocReply(merged.toString()))
    }

    /** 插件配置与 Native 一样读写 YAML（`application.yaml` / `config/plugins/<id>.yaml`）。 */
    private fun parseConfig(text: String): JsonElement =
        runCatching { yaml.decodeFromString(JsonElement.serializer(), text) }
            .getOrElse { JsonObject(emptyMap()) }

    private fun renderConfig(element: JsonElement): String =
        yaml.encodeToString(JsonElement.serializer(), element).trimEnd() + "\n"

    private fun navigate(root: JsonElement, path: String): JsonElement? {
        if (path.isBlank()) return root
        var current: JsonElement = root
        for (segment in path.split('.')) {
            if (segment.isEmpty()) continue
            current = (current as? JsonObject)?.get(segment) ?: return null
        }
        return current
    }

    private fun setAt(root: JsonObject, segments: List<String>, value: JsonElement): JsonObject {
        if (segments.isEmpty()) return value as? JsonObject ?: root
        val head = segments.first()
        val rest = segments.drop(1)
        val existing = root[head]
        val child = if (rest.isEmpty()) value else setAt(existing as? JsonObject ?: JsonObject(emptyMap()), rest, value)
        return JsonObject(root + (head to child))
    }

    private fun storage(plugin: JvmLoadedPlugin, payload: ByteArray): ByteArray {
        val request = StorageWire.decodeRequest(payload)
        val file = safeFile(File(plugin.dataDir), request.path)
        val data = when (request.op) {
            StorageOp.READ -> if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null
            StorageOp.WRITE -> {
                val bytes = request.data ?: ByteArray(0)
                require(bytes.size <= 8 * 1024 * 1024) { "存储对象超过 8 MB" }
                file.parentFile?.mkdirs()
                file.writeBytes(bytes)
                null
            }

            StorageOp.DELETE -> {
                if (file.isFile) file.delete()
                null
            }
        }
        return StorageWire.encodeReply(StorageReply(data))
    }

    private fun classpath(plugin: JvmLoadedPlugin, payload: ByteArray): ByteArray {
        val request = ServiceWire.decode(ClasspathRequest.serializer(), payload)
        val cp: Classpath = when (val namespace = request.pluginId) {
            null -> plugin.classpath
            "moe.lolosia.keel.api.host.ClasspathNames.HOST", "__host__" -> hostClasspath
            else -> byManifestId[namespace]?.classpath ?: hostClasspath
        }
        val reply = when (request.op) {
            ClasspathOp.READ -> ClasspathReply(bytes = cp.read(request.path))
            ClasspathOp.EXISTS -> ClasspathReply(exists = cp.exists(request.path))
            ClasspathOp.LIST -> ClasspathReply(entries = cp.list(request.path))
        }
        return ClasspathWire.encode(reply)
    }

    private fun materialize(plugin: JvmLoadedPlugin, payload: ByteArray): ByteArray {
        val request = ServiceWire.decode(MaterializeRequest.serializer(), payload)
        val target = safeFile(File(plugin.cacheDir, "materialized"), request.path)
        val bytes = plugin.classpath.read(request.path)
        if (bytes != null) {
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
            return ServiceWire.encode(MaterializeReply.serializer(), MaterializeReply(target.absolutePath))
        }
        val entries = plugin.classpath.list(request.path)
        if (entries.isEmpty()) throw IllegalArgumentException("资源不存在：${request.path}")
        for (entry in entries) {
            val content = plugin.classpath.read(entry) ?: continue
            val file = safeFile(File(plugin.cacheDir, "materialized"), entry)
            file.parentFile?.mkdirs()
            file.writeBytes(content)
        }
        return ServiceWire.encode(MaterializeReply.serializer(), MaterializeReply(target.absolutePath))
    }

    private fun safeFile(root: File, path: String): File {
        val normalized = path.replace('\\', '/')
        require(normalized.isNotEmpty() && !normalized.startsWith("/")) { "非法路径：$path" }
        require(normalized.split('/').none { it == ".." || it.isEmpty() }) { "非法路径：$path" }
        require(!Regex("^[A-Za-z]:").containsMatchIn(normalized)) { "非法路径：$path" }
        return File(root, normalized)
    }

    // —— Public API ——

    private fun registerShared(pluginId: Long, payload: ByteArray): ByteArray {
        val registration = ServiceWire.decode(SharedRegistration.serializer(), payload)
        val handle = nextHandle.getAndIncrement()
        val types = (listOf(registration.typeId) + registration.interfaces).toSet()
        shared[handle] = SharedEntry(pluginId, types, registration.overrides.toSet())
        if (registration.singleton) singletons[registration.typeId] = handle
        declarations.putIfAbsent(registration.typeId, Declaration(pluginId, hasBase = false))
        return ServiceWire.encode(SharedHandleReply.serializer(), SharedHandleReply(handle))
    }

    private fun createShared(callerId: Long, payload: ByteArray): ByteArray {
        val request = ServiceWire.decode(SharedCreateRequest.serializer(), payload)
        val provider = declarations[request.typeId]?.pluginId
            ?: singletons[request.typeId]?.let { shared[it]?.owner }
            ?: throw IllegalStateException("类型 ${request.typeId} 没有声明方")
        val handle = nextHandle.getAndIncrement()
        val command = ServiceWire.encode(
            SharedCreateCommand.serializer(),
            SharedCreateCommand(request.typeId, handle),
        )
        val replyBytes = requestPlugin(provider, HostSubjects.PUBLIC_API_CREATE, command)
        val reply = ServiceWire.decode(SharedCreateReply.serializer(), replyBytes)
        val types = (setOf(request.typeId) + reply.interfaces).toSet()
        shared[handle] = SharedEntry(provider, types, reply.overrides.toSet())
        return ServiceWire.encode(SharedHandleReply.serializer(), SharedHandleReply(handle))
    }

    private fun sharedCall(callerId: Long, payload: ByteArray): ByteArray {
        val call = ServiceWire.decode(SharedCall.serializer(), payload)
        val entry = shared[call.handle]
            ?: throw IllegalStateException("共享对象已关闭：${call.handle}")
        if (call.typeId !in entry.types) {
            throw IllegalArgumentException("句柄 ${call.handle} 未导出类型 ${call.typeId}")
        }
        // 有影子（hasBase）的类型，基类调用交给声明方；纯接口 / 无基类类型仍归实例所有者。
        val declaration = declarations[call.typeId]
        val target = if (call.owner) {
            entry.owner
        } else if (declaration?.hasBase == true) {
            declaration.pluginId
        } else {
            entry.owner
        }
        val forwarded = ServiceWire.encode(
            SharedCall.serializer(),
            call.copy(overrides = entry.overrides.sorted()),
        )
        return requestPlugin(target, HostSubjects.SHARED_CALL, forwarded)
    }

    private fun forwardToOwner(payload: ByteArray, subject: Long): ByteArray {
        val handle = when (subject) {
            HostSubjects.SHARED_STREAM_PULL ->
                ServiceWire.decode(SharedStreamPullRequest.serializer(), payload).handle

            else -> ServiceWire.decode(SharedStreamRef.serializer(), payload).handle
        }
        val entry = shared[handle] ?: throw IllegalStateException("共享对象已关闭：$handle")
        return requestPlugin(entry.owner, subject, payload)
    }

    private fun messageRequest(plugin: JvmLoadedPlugin, payload: ByteArray): ByteArray {
        val message = MessageWire.decode(payload)
        val target = byManifestId[message.target]
            ?: throw IllegalStateException("消息目标不可用：${message.target}")
        val forwarded = MessageWire.encode(message.copy(source = plugin.manifest.id))
        return requestPlugin(target.moduleId, KeelProtocol.SUBJECT_MESSAGE, forwarded)
    }

    // —— 日志 ——

    fun info(message: String) {
        println("[Host] $message")
    }

    fun warn(message: String) {
        println("[Host] WARN: $message")
    }

    fun error(message: String) {
        System.err.println("[Host] ERROR: $message")
    }

    fun stop() {
        JvmLogHub.stop()
        scripts.stop()
        KeelScriptBridge.provider = null
        plugins.values.forEach { plugin ->
            JvmHostOutbound.cancelPlugin(plugin.moduleId)
            webSockets.closeAll(plugin.moduleId)
            sites.removePlugin(plugin.moduleId)
        }
        plugins.values.forEach { plugin ->
            runCatching { plugin.shutdown() }
        }
        plugins.values.forEach { plugin ->
            runCatching { plugin.thread?.join(3_000) }
        }
        plugins.values.forEach { plugin ->
            runCatching { (plugin.loader as? java.io.Closeable)?.close() }
        }
        JvmHostOutbound.shutdown()
    }

    // —— HTTP ——

    fun routeCount(): Int = plugins.values.sumOf { it.routes.size }

    fun match(method: String, path: String): Triple<JvmLoadedPlugin, RouteDescriptor, Map<String, String>>? {
        for (plugin in plugins.values) {
            for (route in plugin.routes) {
                if (!route.method.equals(method, ignoreCase = true) || route.websocket) continue
                val params = matchPath(route.path, path) ?: continue
                return Triple(plugin, route, params)
            }
        }
        return null
    }

    /** 找 WebSocket 路由；与普通 HTTP 路由分开，避免 GET 抢握手请求。 */
    fun matchWebSocket(path: String): Triple<JvmLoadedPlugin, RouteDescriptor, Map<String, String>>? {
        for (plugin in plugins.values) {
            for (route in plugin.routes) {
                if (!route.websocket) continue
                val params = matchPath(route.path, path) ?: continue
                return Triple(plugin, route, params)
            }
        }
        return null
    }

    private fun matchPath(pattern: String, path: String): Map<String, String>? {
        val p = pattern.trim('/').split('/').filter { it.isNotEmpty() }
        val a = path.trim('/').split('/').filter { it.isNotEmpty() }
        if (p.size != a.size) return null
        // 无通配的精确路由区分末尾 `/`：`/hello` 不能吞掉站点入口 `/hello/`
        if (p.none { it.startsWith("{") }) {
            val patternTrailing = pattern.length > 1 && pattern.endsWith('/')
            val pathTrailing = path.length > 1 && path.endsWith('/')
            if (patternTrailing != pathTrailing) return null
        }
        val params = mutableMapOf<String, String>()
        for (i in p.indices) {
            val seg = p[i]
            if (seg.startsWith("{") && seg.endsWith("}")) {
                params[seg.substring(1, seg.length - 1)] = a[i]
            } else if (seg != a[i]) {
                return null
            }
        }
        return params
    }

    fun handleHttp(
        plugin: JvmLoadedPlugin,
        route: RouteDescriptor,
        request: HttpRequest,
        pathParameters: Map<String, String>,
        user: UserSnapshot?,
        timeoutMs: Long = 30_000,
    ): HttpRouteResponse {
        val wire = HttpRouteRequest(
            routeId = route.routeId,
            pathParameters = pathParameters,
            request = request,
            user = user,
        )
        val payload = json.encodeToString(HttpRouteRequest.serializer(), wire).encodeToByteArray()
        val reply = requestPlugin(plugin.moduleId, KeelProtocol.SUBJECT_HTTP, payload, timeoutMs)
        return json.decodeFromString(HttpRouteResponse.serializer(), reply.decodeToString())
    }

    /** 拉取流式响应的下一块；插件离线或应答异常时返回 null，调用方结束写流。 */
    fun pullHttpStreamChunk(plugin: JvmLoadedPlugin, streamId: String): HttpStreamChunk? = runCatching {
        val payload = ServiceWire.encode(HttpStreamPull.serializer(), HttpStreamPull(streamId))
        val reply = requestPlugin(
            plugin.moduleId,
            KeelProtocol.SUBJECT_HTTP_STREAM_PULL,
            payload,
            30_000,
        )
        HttpStreamWire.decode(reply)
    }.getOrNull()

    fun closeHttpStream(plugin: JvmLoadedPlugin, streamId: String) {
        runCatching {
            requestPlugin(
                plugin.moduleId,
                KeelProtocol.SUBJECT_HTTP_STREAM_CLOSE,
                ServiceWire.encode(HttpStreamPull.serializer(), HttpStreamPull(streamId)),
                5_000,
            )
        }
    }
}

/** 一个插件的 Host 侧字节通道。 */
private class JvmHostBridgeImpl(
    override val pluginId: Long,
    private val host: JvmHost,
) : KeelHostBridge {

    override fun post(type: Int, subject: Long, payload: ByteArray) {
        host.onPost(pluginId, type, subject, payload)
    }

    override fun request(subject: Long, payload: ByteArray): ByteArray =
        host.onRequest(pluginId, subject, payload)

    override fun respond(correlation: Long, payload: ByteArray) {
        host.onRespond(correlation, payload)
    }

    override fun fail(correlation: Long, code: Int, message: String) {
        host.onFail(correlation, code, message)
    }
}

/** 插件 ClassLoader：JDK / kotlin / bootstrap 走 parent-first，其余 child-first。 */
internal class JvmPluginClassLoader(
    urls: Array<URL>,
    parent: ClassLoader,
) : URLClassLoader(urls, parent) {

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (isParentFirst(name)) return super.loadClass(name, resolve)
        synchronized(getClassLoadingLock(name)) {
            findLoadedClass(name)?.let { return it }
            return try {
                findClass(name)
            } catch (_: ClassNotFoundException) {
                super.loadClass(name, resolve)
            }
        }
    }

    private fun isParentFirst(name: String): Boolean =
        name.startsWith("java.") ||
            name.startsWith("javax.") ||
            name.startsWith("jdk.") ||
            name.startsWith("kotlin.") ||
            name.startsWith("moe.lolosia.keel.abi.jvm.")
}

/**
 * JVM 调试 Host 的启动入口。
 *
 * @param serveMillis null 表示启动、体检后退出；0 表示一直服务；其它值表示服务时长
 */
internal fun runJvmHost(pluginsDir: String, cacheDir: String?, serveMillis: Long?, http: HttpOption) {
    val dirs = moe.lolosia.keel.host.resolveHostDirs(pluginsDir, cacheDir)
    val host = JvmHost(dirs)
    host.loadAll(File(pluginsDir))

    val port: Int? = when (http) {
        HttpOption.Off -> null
        HttpOption.Unspecified -> 7191
        is HttpOption.Port -> http.port
    }
    val server = port?.let { chosen ->
        JvmHttpServer(host, chosen).also { s ->
            s.start()
            println("[Host] HTTP 监听 http://127.0.0.1:$chosen （${host.routeCount()} 条路由）")
        }
    }
    if (server == null) println("[Host] HTTP 已关闭")

    if (serveMillis == null) {
        server?.stop()
        host.stop()
        return
    }
    val latch = CountDownLatch(1)
    val stopping = java.util.concurrent.atomic.AtomicBoolean(false)

    fun stopAll() {
        if (!stopping.compareAndSet(false, true)) return
        server?.stop()
        host.stop()
        latch.countDown()
    }

    Runtime.getRuntime().addShutdownHook(Thread {
        println("[Host] 收到退出信号")
        stopAll()
    })
    if (serveMillis > 0) {
        Thread.sleep(serveMillis)
        stopAll()
    } else {
        // 常驻模式：stdin 控制台（help / stop / plugins）；非交互管道也能用
        JvmConsole(host) { stopAll() }.start()
    }
    latch.await()
}
