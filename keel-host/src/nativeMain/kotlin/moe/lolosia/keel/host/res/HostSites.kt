package moe.lolosia.keel.host.res

import io.ktor.http.decodeURLPart
import kotlin.concurrent.Volatile
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.res.*
import moe.lolosia.keel.classpath.Classpath
import moe.lolosia.keel.host.config.HostConfigs
import moe.lolosia.keel.host.plugin.HostPluginIds
import moe.lolosia.keel.host.plugin.KeelPackageManifest
import moe.lolosia.keel.host.plugin.ResourceMountSpec
import moe.lolosia.keel.host.storage.HostStorage

/**
 * Host 侧站点与静态资源挂载表。
 *
 * 声明式 `plugin.json.mounts` 与编程式 `ctx.resources.mount` 都落在这里：
 * - `files` 只提供文件，没有 index / fallback；
 * - `web` 提供静态站点，根路径回 index，`spa` 打开时其余缺失路径也回 index。
 *
 * 路径是绝对路径，按最长前缀匹配；同路径按 `application.yaml` 的
 * `server.plugin-priority`（越靠前权重越高）仲裁，再按注册顺序。
 * `/` 的 302 目标优先取 `server.root-redirect`，否则取权重最高的插件 `rootRedirect`。
 *
 * 写入发生在泵线程（启动注册、启停 / 卸载），读取发生在 Ktor 线程；表本身是
 * 不可变快照，每次变更新建一份列表再原子替换。
 */
internal object HostSites {

    private class Mount(
        val pluginId: ULong?,
        val pluginName: String?,
        val path: String,
        val kind: SiteKind,
        val resolver: ResourceResolver,
        val index: String,
        val spa: Boolean,
        val exclude: List<String>,
        val policy: ResourcePolicy,
        val priority: Int,
        val order: Long,
        /** `declarative:classpath` / `plugin`，只用于日志与增量清理。 */
        val origin: String,
    )

    private class Redirect(
        val pluginId: ULong,
        val target: String,
        val priority: Int,
        val order: Long,
    )

    @Volatile
    private var mounts: List<Mount> = emptyList()

    @Volatile
    private var redirects: List<Redirect> = emptyList()

    private var dataRoot: String = "."

    private var nextOrder: Long = 0

    fun init(dataRoot: String) {
        this.dataRoot = dataRoot.trimEnd('/', '\\').ifEmpty { "." }
    }

    /** 是否有任何站点挂载或根跳转（AUTO 模式判断插件是否用到 HTTP）。 */
    fun hasAny(): Boolean = mounts.isNotEmpty() || redirects.isNotEmpty()

    /**
     * 注册 `plugin.json` 的声明式挂载。
     *
     * 单个挂载配置非法时只告警并跳过，不让一个静态资源配置把插件启动拖失败。
     */
    fun registerDeclarative(
        pluginId: ULong,
        manifest: KeelPackageManifest,
        classpath: Classpath?,
    ) {
        val name = HostPluginIds.nameOf(pluginId)
        mounts = mounts.filterNot { it.pluginId == pluginId && it.origin.startsWith("declarative:") }
        redirects = redirects.filterNot { it.pluginId == pluginId }

        val priority = priorityOf(name)
        val rootTarget = manifest.rootRedirect?.let(::normalizeRedirect)
        if (manifest.rootRedirect != null && rootTarget == null) {
            Log.warn("忽略 rootRedirect ${manifest.rootRedirect}：只接受以 / 开头的本地路径", tag = "Site")
        }
        if (rootTarget != null) {
            redirects = redirects + Redirect(pluginId, rootTarget, priority, nextOrder++)
        }

        var registered = 0
        manifest.mounts.forEach { spec ->
            if (spec.auth == ResourceAuth.Signed) {
                Log.warn("跳过挂载 ${spec.path}：签名资源尚未启用", tag = "Site")
                return@forEach
            }
            val path = normalizeMountPath(spec.path)
            if (path == null) {
                Log.warn("跳过挂载 ${spec.path}：路径必须是安全的绝对路径", tag = "Site")
                return@forEach
            }
            val kind = when (spec.kind.lowercase()) {
                ResourceMountSpec.KIND_FILES -> SiteKind.Files
                ResourceMountSpec.KIND_WEB -> SiteKind.Web
                else -> {
                    Log.warn("跳过挂载 $path：未知 kind=${spec.kind}", tag = "Site")
                    return@forEach
                }
            }
            val index = if (kind == SiteKind.Web) {
                val cleaned = normalizeResourceRoot(spec.index)
                if (cleaned == null) {
                    Log.warn("跳过挂载 $path：非法 index=${spec.index}", tag = "Site")
                    return@forEach
                }
                cleaned.ifEmpty { "index.html" }
            } else {
                ""
            }
            val resolver = buildDeclarativeResolver(pluginId, spec, classpath)
            if (resolver == null) {
                Log.warn(
                    "跳过挂载 $path：source=${spec.source} root=${spec.root}",
                    tag = "Site",
                )
                return@forEach
            }
            val conflict = mounts.firstOrNull { it.path == path && it.pluginId != pluginId }
            if (conflict != null) {
                Log.info("挂载路径 $path 由多个插件申请，按 server.plugin-priority 选择", tag = "Site")
            }
            mounts = mounts + Mount(
                pluginId = pluginId,
                pluginName = name,
                path = path,
                kind = kind,
                resolver = resolver,
                index = index,
                spa = spec.spa,
                exclude = spec.exclude.mapNotNull(::normalizeExclude),
                policy = spec.toPolicy(),
                priority = priority,
                order = nextOrder++,
                origin = "declarative:${spec.source}",
            )
            registered++
        }
        if (registered > 0 || rootTarget != null) {
            Log.debug("registered $registered site mount(s) for ${name ?: pluginId}", tag = "Site")
        }
    }

    /** 注册插件上报的编程式挂载；同一插件上一轮的编程式挂载先清掉。 */
    fun registerProgrammatic(pluginId: ULong, registration: ResourceRegistration) {
        val name = HostPluginIds.nameOf(pluginId)
        if (name == null) {
            Log.warn("资源挂载时插件 $pluginId 尚未登记 manifest id", tag = "Site")
            return
        }
        val previous = mounts.count { it.pluginId == pluginId && it.origin == "plugin" }
        mounts = mounts.filterNot { it.pluginId == pluginId && it.origin == "plugin" }
        val priority = priorityOf(name)
        var registered = 0
        registration.mounts.forEach { mount ->
            if (mount.policy.auth == ResourceAuth.Signed) {
                Log.warn("跳过编程式挂载 ${mount.path}：签名资源尚未启用", tag = "Site")
                return@forEach
            }
            val full = if (mount.path.startsWith("/")) mount.path else "/res/$name/${mount.path}"
            val path = normalizeMountPath(full)
            if (path == null) {
                Log.warn("跳过编程式挂载 ${mount.path}：路径非法", tag = "Site")
                return@forEach
            }
            mounts = mounts + Mount(
                pluginId = pluginId,
                pluginName = name,
                path = path,
                kind = SiteKind.Files,
                resolver = RemoteResourceResolver(pluginId, mount.mountId),
                index = "",
                spa = false,
                exclude = emptyList(),
                policy = mount.policy,
                priority = priority,
                order = nextOrder++,
                origin = "plugin",
            )
            registered++
        }
        if (registered > 0 || previous > 0) {
            Log.debug("registered $registered programmatic file mount(s) for $name", tag = "Site")
        }
    }

    /** 插件停用 / 卸载 / 启动失败：清掉它的全部挂载与 root 跳转。 */
    fun removePlugin(pluginId: ULong) {
        val snapshot = mounts
        val next = snapshot.filterNot { it.pluginId == pluginId }
        if (next.size != snapshot.size) {
            mounts = next
            Log.debug("unmounted ${snapshot.size - next.size} site mount(s) for $pluginId", tag = "Site")
        }
        redirects = redirects.filterNot { it.pluginId == pluginId }
    }

    /**
     * 按 URL 路径匹配挂载点。
     *
     * 路径在这里统一解码、拒绝 `..` / 反斜杠 / 控制字符；插件永远看不到原始 URL。
     */
    fun match(rawPath: String): SiteMatch? {
        val path = normalizeRequestPath(rawPath) ?: return null
        val mount = mounts
            .asSequence()
            .filter { path.startsWith(it.path) }
            .minWithOrNull(
                compareByDescending<Mount> { it.path.length }
                    .thenBy { it.priority }
                    .thenBy { it.order },
            ) ?: return null
        return SiteMatch(
            pluginId = mount.pluginId,
            pluginName = mount.pluginName,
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

    /**
     * 解析命中的站点。
     *
     * - `files`：只读真实文件；目录路径直接 404。
     * - `web`：根路径回 index；其它路径先找真实文件，缺失时按 `exclude`、扩展名与
     *   `spa` 决定是否回 index。
     */
    suspend fun resolve(match: SiteMatch): SiteResource? = when (match.kind) {
        SiteKind.Files -> {
            if (match.relative.isEmpty()) {
                null
            } else {
                match.resolver.resolve(match.relative)?.let { SiteResource(it, match.relative) }
            }
        }

        SiteKind.Web -> {
            if (match.relative.isEmpty()) {
                match.resolver.resolve(match.index)?.let { SiteResource(it, match.index) }
            } else {
                val direct = match.resolver.resolve(match.relative)
                if (direct != null) {
                    SiteResource(direct, match.relative)
                } else if (canFallback(match)) {
                    match.resolver.resolve(match.index)?.let { SiteResource(it, match.index) }
                } else {
                    null
                }
            }
        }
    }

    /** `GET /` 的 302 目标；配置优先，其次按插件权重选择。 */
    fun rootRedirect(): String? {
        HostConfigs.rootRedirect()?.let { configured ->
            val safe = normalizeRedirect(configured)
            if (safe != null) return safe
            Log.warn("server.root-redirect 不是合法的本地路径：$configured", tag = "Site")
        }
        return redirects
            .minWithOrNull(compareBy<Redirect> { it.priority }.thenBy { it.order })
            ?.target
    }

    /**
     * 缺失路径是否允许回 index。
     *
     * 只有 `spa` 打开、不在 `exclude` 前缀下、且路径最后一段没有扩展名时才回退；
     * `assets/missing.js` 这类请求必须 404，避免把脚本请求换成一整页 HTML。
     */
    private fun canFallback(match: SiteMatch): Boolean {
        if (!match.spa) return false
        val relative = match.relative
        if (relative.isEmpty()) return true
        if (match.exclude.any { relative == it.trimEnd('/') || relative.startsWith(it) }) return false
        val last = relative.trimEnd('/').substringAfterLast('/')
        return last.isNotEmpty() && !last.contains('.')
    }

    private fun buildDeclarativeResolver(
        pluginId: ULong,
        spec: ResourceMountSpec,
        classpath: Classpath?,
    ): ResourceResolver? = when (spec.source.lowercase()) {
        "classpath" -> {
            val root = normalizeResourceRoot(spec.root) ?: return null
            classpath?.let { ClasspathResourceResolver(it, root) }
        }

        "storage" -> {
            val root = normalizeResourceRoot(spec.root) ?: return null
            HostStorage.dataDir(pluginId)?.let { FileResourceResolver(it, root) }
        }

        "file" -> {
            val root = spec.root.trim()
            if (root.isEmpty() || root.contains("..")) return null
            if (isAbsolutePath(root)) {
                FileResourceResolver("", root.trimEnd('/', '\\'))
            } else {
                val relative = normalizeResourceRoot(root) ?: return null
                FileResourceResolver(dataRoot, relative)
            }
        }

        else -> null
    }

    private fun priorityOf(manifestId: String?): Int {
        if (manifestId == null) return Int.MAX_VALUE
        val index = HostConfigs.pluginPriority().indexOf(manifestId)
        return if (index >= 0) index else Int.MAX_VALUE
    }

    /**
     * 归一化请求路径：按段解码，拒绝 `..` / 反斜杠 / 控制字符，保留末尾 `/`。
     *
     * 返回 `null` 表示路径不合法，直接按 404 处理。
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
}
