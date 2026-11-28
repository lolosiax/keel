package moe.lolosia.keel.host.res

import io.ktor.http.decodeURLPart
import kotlin.concurrent.Volatile
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.res.*
import moe.lolosia.keel.classpath.Classpath
import moe.lolosia.keel.host.plugin.HostPluginIds
import moe.lolosia.keel.host.plugin.KeelPackageManifest
import moe.lolosia.keel.host.plugin.ResourceMountSpec
import moe.lolosia.keel.host.storage.HostStorage

/**
 * Host 侧资源挂载表。
 *
 * 两类来源统一成「前缀 + resolver + 策略」：
 * - 声明式 `plugin.json.mounts`：classpath / storage / file，Host 原生读取，零 ABI；
 * - 编程式 `ctx.resources.mount`：resolver 留在插件内，Host 侧用 [RemoteResourceResolver] 代理。
 *
 * 写入发生在泵线程（启动注册、启停 / 卸载），读取发生在 Ktor 线程；表本身是
 * 不可变快照，每次变更新建一份列表再原子替换。匹配按最长前缀优先。
 */
internal object HostResources {

    private class Mount(
        val pluginId: ULong?,
        val prefix: String,
        val resolver: ResourceResolver,
        val policy: ResourcePolicy,
        /** `declarative:classpath` / `plugin`，只用于日志与增量清理。 */
        val origin: String,
    )

    @Volatile
    private var mounts: List<Mount> = emptyList()

    private var dataRoot: String = "."

    fun init(dataRoot: String) {
        this.dataRoot = dataRoot.trimEnd('/', '\\').ifEmpty { "." }
    }

    /**
     * 注册一个挂载点。
     *
     * @param prefix 相对 `"/res/<manifest-id>/"` 的路径；以 `/` 开头时按绝对路径解释
     * @return false 表示前缀非法或与已有挂载冲突
     */
    fun register(
        pluginId: ULong,
        prefix: String,
        resolver: ResourceResolver,
        policy: ResourcePolicy,
        origin: String,
    ): Boolean {
        if (policy.cacheControl.any { it == '\r' || it == '\n' }) {
            Log.warn("资源挂载 Cache-Control 含换行，已拒绝：$prefix", tag = "Res")
            return false
        }
        val manifestId = HostPluginIds.nameOf(pluginId)
        if (manifestId == null) {
            Log.warn("资源挂载时插件 $pluginId 尚未登记 manifest id", tag = "Res")
            return false
        }
        val fullPrefix = fullPrefix(manifestId, prefix) ?: run {
            Log.warn("非法资源挂载前缀：$prefix（plugin=$manifestId）", tag = "Res")
            return false
        }
        if (fullPrefix == "/res/") {
            Log.warn("/res/ 是 Host 保留命名空间，插件不能挂载根", tag = "Res")
            return false
        }

        val snapshot = mounts
        val conflict = snapshot.firstOrNull { it.prefix == fullPrefix }
        if (conflict != null) {
            Log.warn(
                "资源挂载前缀冲突：$fullPrefix 已由 ${conflict.origin} 占用，" +
                    "拒绝 $origin",
                tag = "Res",
            )
            return false
        }

        mounts = (snapshot + Mount(pluginId, fullPrefix, resolver, policy, origin))
            .sortedByDescending { it.prefix.length }
        Log.info("mounted $fullPrefix（$origin）", tag = "Res")
        return true
    }

    /**
     * 注册 `plugin.json` 的声明式挂载。
     *
     * 资源来源非法时只告警并跳过，不让一个静态资源配置把插件启动拖失败。
     */
    fun registerDeclarative(
        pluginId: ULong,
        manifest: KeelPackageManifest,
        classpath: Classpath?,
    ) {
        if (manifest.mounts.isEmpty()) return
        mounts = mounts.filterNot { it.pluginId == pluginId && it.origin.startsWith("declarative:") }
        manifest.mounts.forEach { spec ->
            val resolver = buildDeclarativeResolver(pluginId, spec, classpath)
            if (resolver == null) {
                Log.warn(
                    "跳过资源挂载 ${spec.prefix}：source=${spec.source} root=${spec.root}",
                    tag = "Res",
                )
                return@forEach
            }
            register(
                pluginId = pluginId,
                prefix = spec.prefix,
                resolver = resolver,
                policy = spec.toPolicy(),
                origin = "declarative:${spec.source}",
            )
        }
    }

    /** 注册插件上报的编程式挂载；同一插件上一轮的编程式挂载先清掉。 */
    fun registerProgrammatic(pluginId: ULong, registration: ResourceRegistration) {
        mounts = mounts.filterNot { it.pluginId == pluginId && it.origin == "plugin" }
        registration.mounts.forEach { mount ->
            register(
                pluginId = pluginId,
                prefix = mount.prefix,
                resolver = RemoteResourceResolver(pluginId, mount.mountId),
                policy = mount.policy,
                origin = "plugin",
            )
        }
    }

    /** 插件停用 / 卸载 / 启动失败：清掉它的全部挂载。 */
    fun removePlugin(pluginId: ULong) {
        val snapshot = mounts
        val next = snapshot.filterNot { it.pluginId == pluginId }
        if (next.size == snapshot.size) return
        mounts = next
        Log.info("unmounted ${snapshot.size - next.size} resource mount(s) for $pluginId", tag = "Res")
    }

    /**
     * 按 URL 路径匹配挂载点。
     *
     * 路径在这里统一解码、拒绝 `..` / 反斜杠 / 控制字符；插件永远看不到原始 URL。
     * 返回的 [ResourceMatch.name] 已去掉挂载前缀。
     */
    fun match(path: String): ResourceMatch? {
        if (!path.startsWith("/res/")) return null
        val decoded = try {
            path.removePrefix("/res/").decodeURLPart()
        } catch (_: Throwable) {
            return null
        }
        val name = normalizeName(decoded) ?: return null
        val fullPath = "/res/$name"

        val mount = mounts.firstOrNull { fullPath.startsWith(it.prefix) } ?: return null
        val relative = fullPath.removePrefix(mount.prefix)
        if (relative.isEmpty()) return null
        return ResourceMatch(
            pluginId = mount.pluginId,
            prefix = mount.prefix,
            name = relative,
            resolver = mount.resolver,
            policy = mount.policy,
        )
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

    /**
     * 把插件的相对前缀拼到 `/res/<manifest-id>/` 下。
     *
     * 绝对前缀必须以 `/res/` 开头且至少带一个插件命名段，避免抢占 Host 根。
     */
    private fun fullPrefix(manifestId: String, prefix: String): String? {
        val clean = prefix.trim().replace('\\', '/')
        val absolute = clean.startsWith("/")
        val segments = clean.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." || it.contains(':') }) return null

        if (absolute) {
            if (segments.size < 2 || segments[0] != "res") return null
            return "/" + segments.joinToString("/") + "/"
        }

        val tail = if (segments.isEmpty()) "" else segments.joinToString("/") + "/"
        return "/res/$manifestId/$tail"
    }

    /**
     * 归一化 URL 里的资源名：解码后拒绝 `..` / `.` / 反斜杠 / 控制字符。
     *
     * 空路径（目录）返回 null；目录列表与 index fallback 暂不支持。
     */
    private fun normalizeName(value: String): String? {
        if (value.any { it == '\\' || it.code < 0x20 || it.code == 0x7F }) return null
        val segments = value.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        if (segments.any { it == "." || it == ".." }) return null
        return segments.joinToString("/")
    }
}
