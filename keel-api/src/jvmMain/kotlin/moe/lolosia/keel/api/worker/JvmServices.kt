package moe.lolosia.keel.api.worker

import kotlin.concurrent.Volatile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import moe.lolosia.keel.api.KeelServer
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.Scheduler
import moe.lolosia.keel.api.config.Config
import moe.lolosia.keel.api.config.ConfigDocReply
import moe.lolosia.keel.api.config.ConfigReadReply
import moe.lolosia.keel.api.config.ConfigReadRequest
import moe.lolosia.keel.api.config.ConfigScope
import moe.lolosia.keel.api.config.ConfigWriteRequest
import moe.lolosia.keel.api.event.EventBus
import moe.lolosia.keel.api.host.ClasspathNames
import moe.lolosia.keel.api.host.ClasspathOp
import moe.lolosia.keel.api.host.ClasspathReply
import moe.lolosia.keel.api.host.ClasspathRequest
import moe.lolosia.keel.api.host.DataDirReply
import moe.lolosia.keel.api.host.HostLink
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.host.MaterializeReply
import moe.lolosia.keel.api.host.MaterializeRequest
import moe.lolosia.keel.api.messaging.Message
import moe.lolosia.keel.api.messaging.Messenger
import moe.lolosia.keel.api.PluginRegistry
import moe.lolosia.keel.api.res.Resource
import moe.lolosia.keel.api.res.ResourceAuth
import moe.lolosia.keel.api.res.ResourceMeta
import moe.lolosia.keel.api.res.ResourceMountRegistration
import moe.lolosia.keel.api.res.ResourceMounts
import moe.lolosia.keel.api.res.ResourcePolicy
import moe.lolosia.keel.api.res.ResourcePullReply
import moe.lolosia.keel.api.res.ResourcePullRequest
import moe.lolosia.keel.api.res.ResourceRegistration
import moe.lolosia.keel.api.res.ResourceResolver
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.storage.PluginStorage
import moe.lolosia.keel.api.storage.StorageOp
import moe.lolosia.keel.api.storage.StorageReply
import moe.lolosia.keel.api.storage.StorageRequest
import moe.lolosia.keel.classpath.Classpath
import moe.lolosia.keel.classpath.ClasspathResource

/** 插件侧 [HostLink] 的 JVM 实现：直接走 `KeelHostBridge` 的阻塞字节通道。 */
internal object JvmHostLink : HostLink {

    override fun post(subject: Long, payload: ByteArray) {
        JvmWorker.bridge?.post(moe.lolosia.keel.abi.jvm.KeelProtocol.EVENT_COMMAND, subject, payload)
    }

    override fun request(subject: Long, payload: ByteArray): ByteArray {
        val bridge = JvmWorker.bridge ?: error("插件尚未进入 JVM Worker 运行时")
        return bridge.request(subject, payload)
    }

    override suspend fun requestAsync(subject: Long, payload: ByteArray): ByteArray =
        withContext(Dispatchers.IO) { request(subject, payload) }
}

/** 插件私有 / 主线配置；与 Native 的 `PluginConfig` 同一套事件往返。 */
internal class JvmConfig(
    private val link: HostLink,
    private val scope: ConfigScope,
) : Config {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var document: JsonElement? = null

    override fun <T> read(serializer: KSerializer<T>, path: String): T {
        val snapshot = document ?: fetchDocument().also { document = it }
        val node = resolve(snapshot, path)
        if (node == null) {
            if (serializer.descriptor.isNullable) {
                @Suppress("UNCHECKED_CAST")
                return null as T
            }
            throw NoSuchElementException("配置缺少路径：${scope.name.lowercase()}:$path")
        }
        return json.decodeFromJsonElement(serializer, node)
    }

    override fun <T> write(serializer: KSerializer<T>, value: T, path: String) {
        val element = json.encodeToJsonElement(serializer, value)
        val payload = ServiceWire.encode(
            ConfigWriteRequest.serializer(),
            ConfigWriteRequest(
                scope = scope,
                path = path,
                value = json.encodeToString(JsonElement.serializer(), element),
            ),
        )
        val reply = link.request(HostSubjects.CONFIG_WRITE, payload)
        document = json.parseToJsonElement(ServiceWire.decode(ConfigDocReply.serializer(), reply).document)
    }

    override fun save() = Unit

    override fun reload() {
        document = fetchDocument()
    }

    private fun fetchDocument(): JsonElement {
        val payload = ServiceWire.encode(
            ConfigReadRequest.serializer(),
            ConfigReadRequest(scope = scope, path = ""),
        )
        val reply = ServiceWire.decode(
            ConfigReadReply.serializer(),
            link.request(HostSubjects.CONFIG_READ, payload),
        )
        return reply.value?.let { json.parseToJsonElement(it) } ?: JsonObject(emptyMap())
    }

    private fun resolve(root: JsonElement, path: String): JsonElement? {
        if (path.isBlank()) return root
        var current = root
        for (segment in path.split('.')) {
            if (segment.isEmpty()) continue
            current = (current as? JsonObject)?.get(segment) ?: return null
        }
        return current
    }
}

/** 插件命名空间存储；路径校验与上限在 Host 侧完成。 */
internal class JvmStorage(private val link: HostLink) : PluginStorage {

    override suspend fun read(path: String): ByteArray? = request(StorageOp.READ, path, null)

    override suspend fun write(path: String, bytes: ByteArray) {
        request(StorageOp.WRITE, path, bytes)
    }

    override suspend fun delete(path: String) {
        request(StorageOp.DELETE, path, null)
    }

    private fun request(op: StorageOp, path: String, data: ByteArray?): ByteArray? {
        val payload = ServiceWire.encode(
            StorageRequest.serializer(),
            StorageRequest(op = op, path = path, data = data),
        )
        val reply = ServiceWire.decode(
            StorageReply.serializer(),
            link.request(HostSubjects.STORAGE, payload),
        )
        return reply.data
    }
}

/** 经 Host 反向请求读取资源的 Classpath 实现。 */
internal class JvmHostClasspathClient(private val namespace: String?) : Classpath {

    override val entries: List<String> get() = list("")

    override fun read(path: String): ByteArray? = request(ClasspathOp.READ, path).bytes

    override fun list(prefix: String): List<String> =
        request(ClasspathOp.LIST, prefix).entries ?: emptyList()

    override fun exists(path: String): Boolean = request(ClasspathOp.EXISTS, path).exists

    override val scheme: String = "keel"

    override val origin: String get() = "keel://${namespace ?: "self"}"

    override fun of(pluginId: String): Classpath = JvmHostClasspathClient(pluginId)

    private fun request(op: ClasspathOp, path: String): ClasspathReply =
        ServiceWire.decode(
            ClasspathReply.serializer(),
            JvmHostLink.request(
                HostSubjects.CLASSPATH,
                ServiceWire.encode(
                    ClasspathRequest.serializer(),
                    ClasspathRequest(op = op, path = path, pluginId = namespace),
                ),
            ),
        )
}

/** 插件自己的资源视图：自身优先，缺失回落 Host。 */
internal class JvmClasspath : Classpath {

    private val own = JvmHostClasspathClient(namespace = null)
    private val host = JvmHostClasspathClient(ClasspathNames.HOST)

    override val entries: List<String> get() = (own.entries + host.entries).distinct().sorted()

    override fun read(path: String): ByteArray? = own.read(path) ?: host.read(path)

    override fun open(path: String): ClasspathResource? = own.open(path) ?: host.open(path)

    override fun list(prefix: String): List<String> =
        (own.list(prefix) + host.list(prefix)).distinct().sorted()

    override fun exists(path: String): Boolean = own.exists(path) || host.exists(path)

    override val scheme: String = "keel"

    override val origin: String get() = own.origin

    override fun of(pluginId: String): Classpath = JvmHostClasspathClient(pluginId)
}

/** 插件消息入口。 */
internal object JvmMessenger : Messenger {

    override fun post(message: Message) {
        JvmHostLink.post(
            HostSubjects.MESSAGE_POST,
            ServiceWire.encode(Message.serializer(), message),
        )
    }

    override suspend fun request(message: Message, timeoutMs: Long): ByteArray =
        JvmHostLink.requestAsync(
            HostSubjects.MESSAGE_REQUEST,
            ServiceWire.encode(Message.serializer(), message),
        )
}

internal class JvmServer(
    override val config: Config,
    override val storage: PluginStorage,
) : KeelServer {

    override val classpath: Classpath get() = JvmHostClasspathClient(ClasspathNames.HOST)
    override val scheduler: Scheduler get() = JvmScheduler
    override val events: EventBus get() = error("事件总线尚未在 JVM 调试运行时实现")
    override val messenger: Messenger get() = JvmMessenger
    override val plugins: PluginRegistry get() = error("插件注册表尚未在 JVM 调试运行时实现")
}

/**
 * 编程式资源挂载的插件侧实现。
 *
 * 挂载表在启用时一次性发给 Host；Host 通过 `RESOURCE_RESOLVE` / `RESOURCE_PULL`
 * 反向请求读取内容。
 */
internal object JvmResources : ResourceMounts {

    private class Mount(
        val id: String,
        val path: String,
        val policy: ResourcePolicy,
        val resolver: ResourceResolver,
    )

    private val mounts = mutableListOf<Mount>()
    private var nextId = 0

    fun reset() {
        mounts.clear()
        nextId = 0
    }

    override fun mount(path: String, resolver: ResourceResolver, policy: ResourcePolicy) {
        require(policy.auth != ResourceAuth.Signed) { "signed 资源鉴权尚未实现" }
        val normalized = normalizeMountPath(path)
        val id = "m${nextId++}"
        mounts.removeAll { it.path == normalized }
        mounts += Mount(id, normalized, policy, resolver)
    }

    fun publish() {
        val registration = ResourceRegistration(
            mounts = mounts.map {
                ResourceMountRegistration(mountId = it.id, path = it.path, policy = it.policy)
            },
        )
        JvmHostLink.post(
            HostSubjects.RESOURCE_REGISTER,
            ServiceWire.encode(ResourceRegistration.serializer(), registration),
        )
    }

    suspend fun resolve(mountId: String, name: String): ResourceMeta {
        val resource = resolveResource(mountId, name) ?: return ResourceMeta(found = false)
        return ResourceMeta(
            found = true,
            size = resource.size,
            lastModified = resource.lastModified,
            contentType = resource.contentType,
            etag = resource.etag,
            seekable = resource.seekable,
        )
    }

    suspend fun pull(request: ResourcePullRequest): ResourcePullReply {
        val resource = resolveResource(request.mountId, request.name)
            ?: return ResourcePullReply(found = false, eof = true)
        val bytes = resource.open(request.offset, request.length).toList()
            .fold(ByteArray(0)) { acc, chunk -> acc + chunk }
        val limited = if (request.length != null && bytes.size > request.length) {
            bytes.copyOf(request.length.toInt())
        } else {
            bytes
        }
        return ResourcePullReply(bytes = limited, eof = true)
    }

    private suspend fun resolveResource(mountId: String, name: String): Resource? {
        val mount = mounts.firstOrNull { it.id == mountId } ?: return null
        if (name.contains("..")) return null
        return runCatching { mount.resolver.resolve(name) }.getOrNull()
    }

    private fun normalizeMountPath(path: String): String {
        val pluginId = JvmWorker.metadata?.id.orEmpty()
        val base = if (path.startsWith("/")) {
            path
        } else {
            "/res/$pluginId/${path.trim('/')}"
        }
        return if (base.endsWith("/")) base else "$base/"
    }
}
