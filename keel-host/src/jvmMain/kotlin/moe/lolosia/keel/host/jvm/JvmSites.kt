package moe.lolosia.keel.host.jvm

import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import moe.lolosia.keel.abi.jvm.KeelProtocol
import moe.lolosia.keel.api.res.ByteArrayResource
import moe.lolosia.keel.api.res.Resource
import moe.lolosia.keel.api.res.ResourceAuth
import moe.lolosia.keel.api.res.ResourceMeta
import moe.lolosia.keel.api.res.ResourceMountRegistration
import moe.lolosia.keel.api.res.ResourcePolicy
import moe.lolosia.keel.api.res.ResourcePullReply
import moe.lolosia.keel.api.res.ResourcePullRequest
import moe.lolosia.keel.api.res.ResourceRegistration
import moe.lolosia.keel.api.res.ResourceResolveRequest
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.storage.StorageOp
import moe.lolosia.keel.api.storage.StorageReply
import moe.lolosia.keel.api.storage.StorageRequest

/**
 * Host 侧站点与静态资源挂载表（JVM 调试版）。
 *
 * 与 Native 的 `HostSites` / `HostSitesHttp` 语义一致：
 * - `plugin.json.mounts` 的声明式挂载在加载时登记，`ctx.resources.mount` 的编程式挂载
 *   在上报 `RESOURCE_REGISTER` 时登记；
 * - `files` 只提供文件；`web` 根路径回 index，`spa` 打开时缺失路径也回 index；
 * - 路径按最长前缀匹配，`/res/` 是资源保留命名空间。
 *
 * 为了调试回路保持简单，classpath / storage 资源整块读入内存；编程式挂载仍走
 * `RESOURCE_RESOLVE` / `RESOURCE_PULL` 反向请求。
 */
internal class JvmSites(private val host: JvmHost) {

    internal enum class Kind { Files, Web }

    private class Mount(
        val pluginId: Long,
        val pluginName: String,
        val path: String,
        val kind: Kind,
        val resolver: suspend (String) -> Resource?,
        val index: String,
        val spa: Boolean,
        val exclude: List<String>,
        val policy: ResourcePolicy,
        val order: Int,
        val origin: String,
    )

    private class Redirect(val pluginId: Long, val target: String, val order: Int)

    /** 一次命中的挂载点。 */
    class Match(
        val pluginId: Long,
        val mountPath: String,
        val relative: String,
        val kind: Kind,
        val resolver: suspend (String) -> Resource?,
        val index: String,
        val spa: Boolean,
        val exclude: List<String>,
        val policy: ResourcePolicy,
    )

    private val mounts = CopyOnWriteArrayList<Mount>()
    private val redirects = CopyOnWriteArrayList<Redirect>()
    private val nextOrder = AtomicInteger()

    /** 登记 `plugin.json` 的声明式挂载；同一插件上一轮的声明式挂载先清掉。 */
    fun registerDeclarative(plugin: JvmLoadedPlugin) {
        val manifest = plugin.manifest
        mounts.removeAll { it.pluginId == plugin.moduleId && it.origin.startsWith("declarative:") }
        redirects.removeAll { it.pluginId == plugin.moduleId }

        normalizeRedirect(manifest.rootRedirect)?.let { target ->
            redirects += Redirect(plugin.moduleId, target, nextOrder.incrementAndGet())
        }

        var registered = 0
        for (spec in manifest.mounts) {
            if (spec.auth.equals("signed", ignoreCase = true)) {
                host.warn("跳过挂载 ${spec.path}：签名资源尚未启用")
                continue
            }
            val path = normalizeMountPath(spec.path) ?: run {
                host.warn("跳过挂载 ${spec.path}：路径必须是安全的绝对路径")
                null
            } ?: continue

            val kind = when (spec.kind.lowercase()) {
                "files" -> Kind.Files
                "web" -> Kind.Web
                else -> {
                    host.warn("跳过挂载 $path：未知 kind=${spec.kind}")
                    continue
                }
            }
            val index = if (kind == Kind.Web) {
                val cleaned = normalizeResourceRoot(spec.index) ?: run {
                    host.warn("跳过挂载 $path：非法 index=${spec.index}")
                    null
                } ?: continue
                cleaned.ifEmpty { "index.html" }
            } else {
                ""
            }
            val resolver = buildDeclarativeResolver(plugin, spec) ?: run {
                host.warn("跳过挂载 $path：source=${spec.source} root=${spec.root}")
                null
            } ?: continue

            mounts += Mount(
                pluginId = plugin.moduleId,
                pluginName = manifest.id,
                path = path,
                kind = kind,
                resolver = resolver,
                index = index,
                spa = spec.spa,
                exclude = spec.exclude.mapNotNull(::normalizeExclude),
                policy = spec.toPolicy(),
                order = nextOrder.incrementAndGet(),
                origin = "declarative:${spec.source}",
            )
            registered++
        }
        if (registered > 0 || manifest.rootRedirect != null) {
            host.info("插件 ${manifest.id} 登记了 $registered 个静态挂载")
        }
    }

    /** 登记插件上报的编程式挂载；同一插件上一轮的编程式挂载先清掉。 */
    fun registerProgrammatic(plugin: JvmLoadedPlugin, registration: ResourceRegistration) {
        mounts.removeAll { it.pluginId == plugin.moduleId && it.origin == "plugin" }
        var registered = 0
        for (mount in registration.mounts) {
            if (mount.policy.auth == ResourceAuth.Signed) {
                host.warn("跳过编程式挂载 ${mount.path}：签名资源尚未启用")
                continue
            }
            val path = normalizeMountPath(programmaticPath(plugin.manifest.id, mount)) ?: continue
            mounts += Mount(
                pluginId = plugin.moduleId,
                pluginName = plugin.manifest.id,
                path = path,
                kind = Kind.Files,
                resolver = remoteResolver(plugin, mount.mountId),
                index = "",
                spa = false,
                exclude = emptyList(),
                policy = mount.policy,
                order = nextOrder.incrementAndGet(),
                origin = "plugin",
            )
            registered++
        }
        if (registered > 0) {
            host.info("插件 ${plugin.manifest.id} 登记了 $registered 个编程式挂载")
        }
    }

    /** 插件停用 / 卸载：清掉它的全部挂载与 root 跳转。 */
    fun removePlugin(pluginId: Long) {
        mounts.removeAll { it.pluginId == pluginId }
        redirects.removeAll { it.pluginId == pluginId }
    }

    /** `GET /` 的 302 目标：按登记顺序取权重最高的插件。 */
    fun rootRedirect(): String? = redirects.minByOrNull { it.order }?.target

    /** 按 URL 路径匹配挂载点；路径在这里统一归一化，拒绝 `..` / 反斜杠 / 控制字符。 */
    fun match(rawPath: String): Match? {
        val path = normalizeRequestPath(rawPath) ?: return null
        val mount = mounts
            .asSequence()
            .filter { path.startsWith(it.path) }
            .minWithOrNull(compareByDescending<Mount> { it.path.length }.thenBy { it.order })
            ?: return null
        return Match(
            pluginId = mount.pluginId,
            mountPath = mount.path,
            relative = path.removePrefix(mount.path),
            kind = mount.kind,
            resolver = mount.resolver,
            index = mount.index,
            spa = mount.spa,
            exclude = mount.exclude,
            policy = mount.policy,
        )
    }

    /** 解析命中的站点：`files` 只读真实文件；`web` 按 index / spa 规则回退。 */
    suspend fun resolve(match: Match): Resource? = when (match.kind) {
        Kind.Files -> {
            if (match.relative.isEmpty()) {
                null
            } else {
                match.resolver(match.relative)
            }
        }

        Kind.Web -> {
            if (match.relative.isEmpty()) {
                match.resolver(match.index)
            } else {
                match.resolver(match.relative) ?: if (canFallback(match)) match.resolver(match.index) else null
            }
        }
    }

    /** 缺失路径是否允许回 index：只有 spa、不在 exclude 下、且末段没有扩展名才回退。 */
    private fun canFallback(match: Match): Boolean {
        if (!match.spa) return false
        val relative = match.relative
        if (relative.isEmpty()) return true
        if (match.exclude.any { relative == it.trimEnd('/') || relative.startsWith(it) }) return false
        val last = relative.trimEnd('/').substringAfterLast('/')
        return last.isNotEmpty() && !last.contains('.')
    }

    private fun buildDeclarativeResolver(
        plugin: JvmLoadedPlugin,
        spec: JvmMountSpec,
    ): (suspend (String) -> Resource?)? = when (spec.source.lowercase()) {
        "classpath" -> {
            val root = normalizeResourceRoot(spec.root) ?: return null
            val cp = plugin.classpath
            val resolver: suspend (String) -> Resource? = { name ->
                val key = if (root.isEmpty()) name else "$root/$name"
                cp.read(key)?.let { ByteArrayResource(name = name, bytes = it) }
            }
            resolver
        }

        "storage" -> {
            val root = normalizeResourceRoot(spec.root) ?: return null
            val dataDir = java.io.File(plugin.dataDir)
            val resolver: suspend (String) -> Resource? = { name ->
                val key = if (root.isEmpty()) name else "$root/$name"
                val file = java.io.File(dataDir, key)
                if (!file.canonicalPath.startsWith(dataDir.canonicalPath)) {
                    null
                } else if (!file.isFile) {
                    null
                } else {
                    ByteArrayResource(name = name, bytes = file.readBytes(), lastModified = file.lastModified())
                }
            }
            resolver
        }

        else -> null
    }

    /**
     * 编程式挂载：`RESOURCE_RESOLVE` 取元信息，`RESOURCE_PULL` 整块取内容。
     *
     * JVM 调试回路不做分块拉取；资源大小通常很小，整块读入更简单。
     */
    private fun remoteResolver(plugin: JvmLoadedPlugin, mountId: String): suspend (String) -> Resource? {
        val moduleId = plugin.moduleId
        return { name ->
            withContext(Dispatchers.IO) {
                val metaPayload = ServiceWire.encode(
                    ResourceResolveRequest.serializer(),
                    ResourceResolveRequest(mountId, name),
                )
                val meta = ServiceWire.decode(
                    ResourceMeta.serializer(),
                    host.requestPlugin(moduleId, KeelProtocol.SUBJECT_RESOURCE_RESOLVE, metaPayload),
                )
                if (!meta.found) {
                    null
                } else {
                    val pullPayload = ServiceWire.encode(
                        ResourcePullRequest.serializer(),
                        ResourcePullRequest(mountId = mountId, name = name, offset = 0, length = meta.size),
                    )
                    val pull = ServiceWire.decode(
                        ResourcePullReply.serializer(),
                        host.requestPlugin(moduleId, KeelProtocol.SUBJECT_RESOURCE_PULL, pullPayload),
                    )
                    if (!pull.found) {
                        null
                    } else {
                        ByteArrayResource(
                            name = name,
                            bytes = pull.bytes,
                            contentType = meta.contentType,
                            lastModified = meta.lastModified,
                            etag = meta.etag,
                        )
                    }
                }
            }
        }
    }

    private fun programmaticPath(pluginId: String, mount: ResourceMountRegistration): String =
        if (mount.path.startsWith("/")) mount.path else "/res/$pluginId/${mount.path}"

    // —— HTTP 出口 ——

    /**
     * 资源出口：鉴权、条件请求、单段 Range、Content-Type 与流式写出。
     */
    suspend fun serve(call: ApplicationCall, match: Match) {
        val method = call.request.httpMethod.value
        val path = call.request.path()
        if (!requireResourceAccess(call, match.policy, "$method $path")) return

        val resource = try {
            resolve(match)
        } catch (t: Throwable) {
            host.warn("$method $path 站点解析失败：${t.message}")
            call.respondText("资源解析失败", status = HttpStatusCode.InternalServerError)
            return
        }
        if (resource == null) {
            call.respondText("not found", status = HttpStatusCode.NotFound)
            return
        }
        serveResource(call, resource, match.policy)
    }

    private suspend fun requireResourceAccess(
        call: ApplicationCall,
        policy: ResourcePolicy,
        label: String,
    ): Boolean {
        when (policy.auth) {
            ResourceAuth.None -> return true
            ResourceAuth.Signed -> {
                call.respondText("签名资源尚未启用", status = HttpStatusCode.NotImplemented)
                return false
            }

            ResourceAuth.Bearer -> Unit
        }

        val token = bearerToken(call.request.headers[HttpHeaders.Authorization])
        val user = if (token == null) {
            null
        } else {
            try {
                host.auth.authenticate(token)
            } catch (e: JvmAuthUnavailableException) {
                host.warn("$label 认证失败：${e.message}")
                call.respondText(e.message ?: "认证服务不可用", status = HttpStatusCode.ServiceUnavailable)
                return false
            }
        }
        if (user == null) {
            call.respondText("身份认证失败，请重新登录", status = HttpStatusCode.Unauthorized)
            return false
        }

        val permission = policy.permission ?: return true
        if (!host.auth.hasAuthorizer()) {
            call.respondText("服务未安装授权实现", status = HttpStatusCode.ServiceUnavailable)
            return false
        }
        val granted = try {
            host.auth.authorize(user.id, listOf(permission))
        } catch (e: JvmAuthUnavailableException) {
            host.warn("$label 授权失败：${e.message}")
            call.respondText(e.message ?: "授权服务不可用", status = HttpStatusCode.ServiceUnavailable)
            return false
        }
        if (!granted) {
            call.respondText("没有权限访问该资源", status = HttpStatusCode.Forbidden)
            return false
        }
        return true
    }

    private suspend fun serveResource(
        call: ApplicationCall,
        resource: Resource,
        policy: ResourcePolicy,
    ) {
        val size = resource.size
        val lastModified = resource.lastModified
        val etag = (resource.etag ?: if (size != null && lastModified != null) {
            """W/"$size-$lastModified""""
        } else {
            null
        })?.takeIf { value -> value.none { it == '\r' || it == '\n' } }

        etag?.let { call.response.headers.append(HttpHeaders.ETag, it, safeOnly = false) }
        lastModified?.let {
            call.response.headers.append(
                HttpHeaders.LastModified,
                GMTDate(it).toHttpDate(),
                safeOnly = false,
            )
        }
        if (policy.cacheControl.isNotBlank()) {
            call.response.headers.append(
                HttpHeaders.CacheControl,
                policy.cacheControl,
                safeOnly = false,
            )
        }
        if (resource.seekable && size != null) {
            call.response.headers.append(HttpHeaders.AcceptRanges, "bytes", safeOnly = false)
        }

        // 条件请求：If-None-Match 优先于 If-Modified-Since
        val ifNoneMatch = call.request.headers[HttpHeaders.IfNoneMatch]
        if (etagMatches(ifNoneMatch, etag)) {
            call.respondText("", status = HttpStatusCode.NotModified)
            return
        }
        if (ifNoneMatch == null && lastModified != null) {
            val sinceMs = call.request.headers[HttpHeaders.IfModifiedSince]?.let {
                runCatching { it.fromHttpToGmtDate().timestamp }.getOrNull()
            }
            if (sinceMs != null && lastModified / 1000 <= sinceMs / 1000) {
                call.respondText("", status = HttpStatusCode.NotModified)
                return
            }
        }

        // 单段 Range；资源不可 seek 或长度未知时按 RFC 忽略 Range，返回 200 全量
        var start = 0L
        var endExclusive: Long? = size
        var partial = false
        val rangeHeader = call.request.headers[HttpHeaders.Range]
        if (rangeHeader != null && resource.seekable && size != null && size > 0) {
            val spec = parseRangesSpecifier(rangeHeader)
            if (spec != null && spec.ranges.size == 1) {
                val range = resolveRange(spec.ranges.single(), size)
                if (range == null) {
                    call.response.headers.append(
                        HttpHeaders.ContentRange,
                        "bytes */$size",
                        safeOnly = false,
                    )
                    call.respondText("请求的 Range 超出资源范围", status = HttpStatusCode.RequestedRangeNotSatisfiable)
                    return
                }
                start = range.first
                endExclusive = range.last + 1
                partial = true
            }
        }

        val length = endExclusive?.let { it - start }
        val status = if (partial) HttpStatusCode.PartialContent else HttpStatusCode.OK
        val contentType = resource.contentType
            ?.let { runCatching { ContentType.parse(it) }.getOrNull() }
            ?: ContentType.defaultForFilePath(resource.name)

        if (partial) {
            call.response.headers.append(
                HttpHeaders.ContentRange,
                contentRangeHeaderValue(
                    range = start until endExclusive!!,
                    fullLength = size,
                    unit = RangeUnits.Bytes,
                ),
                safeOnly = false,
            )
        }

        if (call.request.httpMethod.value.equals(HttpMethod.Head.value, ignoreCase = true)) {
            call.respondBytesWriter(contentType, status, length) { }
            return
        }

        call.respondBytesWriter(contentType, status, length) {
            resource.open(start, length).collect { chunk ->
                if (chunk.isNotEmpty()) writeFully(chunk)
            }
        }
    }

    private fun resolveRange(range: ContentRange, size: Long): LongRange? = when (range) {
        is ContentRange.Bounded -> {
            if (range.from >= size) {
                null
            } else {
                val end = minOf(range.to, size - 1)
                if (end < range.from) null else range.from..end
            }
        }

        is ContentRange.TailFrom -> if (range.from >= size) null else range.from..(size - 1)

        is ContentRange.Suffix -> {
            if (range.lastCount <= 0) null
            else maxOf(0L, size - range.lastCount)..(size - 1)
        }
    }

    private fun etagMatches(header: String?, etag: String?): Boolean {
        if (header == null || etag == null) return false
        if (header.trim() == "*") return true
        val target = normalizeEtag(etag)
        return header.split(',').any { normalizeEtag(it.trim()) == target }
    }

    private fun normalizeEtag(value: String): String =
        value.trim().removePrefix("W/").trim().trim('"')

    // —— 路径归一化 ——

    /**
     * 归一化请求路径：按段解码，拒绝 `..` / 反斜杠 / 控制字符，保留末尾 `/`。
     */
    private fun normalizeRequestPath(value: String): String? {
        if (value.isEmpty() || value[0] != '/') return null
        if (value.any { it.code < 0x20 || it.code == 0x7F }) return null
        val trailing = value.length > 1 && value.endsWith('/')
        val segments = value.split('/')
            .filter { it.isNotEmpty() }
            .map { raw ->
                val decoded = try {
                    raw.decodeURLPart()
                } catch (_: Throwable) {
                    return null
                }
                if (decoded.isEmpty() || decoded == "." || decoded == "..") return null
                if (decoded.any { it == '/' || it == '\\' || it.code < 0x20 || it.code == 0x7F }) {
                    return null
                }
                decoded
            }
        if (segments.isEmpty()) return "/"
        return "/" + segments.joinToString("/") + if (trailing) "/" else ""
    }

    /** 归一化挂载路径：必须是绝对路径，统一以 `/` 结尾。 */
    private fun normalizeMountPath(value: String): String? {
        val clean = value.trim().replace('\\', '/')
        if (clean.isEmpty() || !clean.startsWith("/")) return null
        if (clean.any { it.code < 0x20 || it.code == 0x7F }) return null
        val segments = clean.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." || it.contains(':') }) return null
        if (segments.isEmpty()) return "/"
        return "/" + segments.joinToString("/") + "/"
    }

    /** `exclude` 是相对挂载根的前缀；统一成 `prefix/`，使用前缀匹配。 */
    private fun normalizeExclude(value: String): String? {
        val clean = value.trim().replace('\\', '/').trim('/')
        if (clean.isEmpty()) return null
        val segments = clean.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." || it.contains(':') }) return null
        return segments.joinToString("/") + "/"
    }

    /** root 跳转只接受本地绝对路径，拒绝 `//host` 这类协议相对地址。 */
    private fun normalizeRedirect(value: String?): String? {
        val target = value?.trim() ?: return null
        if (target.isEmpty() || !target.startsWith("/") || target.startsWith("//")) return null
        if (target.any { it == '\r' || it == '\n' }) return null
        return target
    }

    /** mount root / index 是资源内的相对路径；空串表示资源根。 */
    private fun normalizeResourceRoot(value: String): String? {
        val clean = value.trim().replace('\\', '/').trim('/')
        if (clean.isEmpty()) return ""
        val segments = clean.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." }) return null
        return segments.joinToString("/")
    }

    private fun JvmMountSpec.toPolicy(): ResourcePolicy = ResourcePolicy(
        auth = when (auth.lowercase()) {
            "bearer" -> ResourceAuth.Bearer
            "signed" -> ResourceAuth.Signed
            else -> ResourceAuth.None
        },
        permission = permission,
        cacheControl = cacheControl,
    )

    private fun bearerToken(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val trimmed = value.trim()
        if (!trimmed.startsWith("Bearer ", ignoreCase = true)) return null
        return trimmed.substring(7).trim().takeIf { it.isNotEmpty() }
    }
}
