package moe.lolosia.keel.api.worker

import moe.lolosia.keel.api.error.WrongThreadException
import moe.lolosia.keel.api.host.HostSubjects
import moe.lolosia.keel.api.res.*
import moe.lolosia.keel.api.service.ServiceWire

/**
 * 插件侧资源挂载表。
 *
 * 与 [PluginRoutes] 同构：`onLoad` / `onEnable` 期间注册，启用完成后一次性上报 Host；
 * 之后 Host 按 mountId 发 resolve / pull / close，由 [ResourceStreams] 维持会话。
 * 只在 Worker 线程注册；读路径挂在 WorkerScope 上执行。
 */
internal object PluginResources : ResourceMounts {

    private class Entry(
        val mountId: String,
        val path: String,
        val resolver: ResourceResolver,
        val policy: ResourcePolicy,
    )

    private val entries = mutableListOf<Entry>()

    private var nextId: Int = 0

    /** 已经上报过；之后不再接受增量挂载，避免「注册了但 Host 不知道」。 */
    private var published: Boolean = false

    fun reset() {
        entries.clear()
        nextId = 0
        published = false
        ResourceStreams.reset()
    }

    override fun mount(
        path: String,
        resolver: ResourceResolver,
        policy: ResourcePolicy,
    ) {
        if (!PluginThreads.isWorker()) {
            throw WrongThreadException(
                "ctx.resources.mount",
                "资源挂载只能在 Worker 线程注册；在协程里请用 ctx.onWorker { ctx.resources.mount(...) }",
            )
        }
        check(!published) { "资源挂载必须在 onLoad / onEnable 阶段注册" }
        require(policy.auth != ResourceAuth.Signed) {
            "签名资源尚未启用：$path"
        }
        val normalized = normalizePath(path)
            ?: throw IllegalArgumentException("非法资源挂载路径：$path")
        val mountId = "rm${++nextId}"
        entries += Entry(mountId, normalized, resolver, policy)
    }

    /** 启用完成后把挂载表发给 Host；空表也要发，用于清掉上一轮的旧挂载。 */
    fun publish() {
        val registration = ResourceRegistration(
            mounts = entries.map {
                ResourceMountRegistration(it.mountId, it.path, it.policy)
            },
        )
        sendToHost(
            HostSubjects.RESOURCE_REGISTER.toULong(),
            ServiceWire.encode(ResourceRegistration.serializer(), registration),
        )
        published = true
    }

    /** 解析逻辑路径；Host 已经做过路径归一化与越界检查。 */
    suspend fun resolve(mountId: String, name: String): ResourceMeta {
        val entry = entries.firstOrNull { it.mountId == mountId }
            ?: return ResourceMeta(found = false)
        val resource = entry.resolver.resolve(name) ?: return ResourceMeta(found = false)
        return ResourceMeta(
            found = true,
            size = resource.size,
            lastModified = resource.lastModified,
            contentType = resource.contentType,
            etag = resource.etag,
            seekable = resource.seekable,
        )
    }

    /** Host 拉取内容；首次建立会话，后续沿用 sessionId。 */
    suspend fun pull(request: ResourcePullRequest): ResourcePullReply {
        val sessionId = request.sessionId
        if (sessionId != null) return ResourceStreams.pull(sessionId)

        val entry = entries.firstOrNull { it.mountId == request.mountId }
            ?: return ResourcePullReply(found = false, eof = true)
        val resource = entry.resolver.resolve(request.name)
            ?: return ResourcePullReply(found = false, eof = true)

        val offset = if (resource.seekable) request.offset.coerceAtLeast(0) else 0
        val length = if (resource.seekable) request.length else null
        return ResourceStreams.open(resource.open(offset, length))
    }

    fun close(sessionId: String) {
        ResourceStreams.close(sessionId)
    }

    /**
     * 归一化挂载路径：统一 `/`，去掉首尾斜杠；保留「绝对挂载」的前导 `/`。
     *
     * 返回 `null` 表示路径非法。相对路径由 Host 拼到 `/res/<manifest-id>/` 下。
     */
    private fun normalizePath(path: String): String? {
        val clean = path.trim().replace('\\', '/')
        if (clean.any { it.code < 0x20 || it.code == 0x7F }) return null
        val absolute = clean.startsWith("/")
        val segments = clean.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." || it.contains(':') }) return null
        val joined = segments.joinToString("/")
        return when {
            joined.isEmpty() -> if (absolute) null else ""
            absolute -> "/$joined/"
            else -> "$joined/"
        }
    }
}
