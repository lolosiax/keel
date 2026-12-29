package moe.lolosia.keel.host.plugin

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.classpath.Classpath
import moe.lolosia.keel.classpath.PrefixedClasspath
import moe.lolosia.keel.classpath.ZipClasspath
import moe.lolosia.keel.classpath.readEmbeddedPluginBundleBytes

/**
 * `bundle.json.http`：构建期 `keelPlugin.executable.http {}` 写入的默认 HTTP 配置。
 *
 * 旧 bundle 没有这一段时按 `on` + 7191 处理，保持旧版「内嵌 bundle 默认监听 7191」的行为。
 */
@Serializable
data class BundleHttpConfig(
    /** `auto`（看插件是否用到 HTTP）/ `on` / `off`。 */
    val mode: String = MODE_ON,
    val port: Int = 7191,
    val host: String = "127.0.0.1",
) {
    companion object {
        const val MODE_AUTO = "auto"
        const val MODE_ON = "on"
        const val MODE_OFF = "off"
    }
}

/** `bundle.json` 里 Host 关心的字段。 */
@Serializable
private data class BundleIndex(
    val format: Int = 1,
    val target: String = "",
    val http: BundleHttpConfig? = null,
)

/**
 * 可执行文件内嵌的插件 bundle（`KELB` zstd 容器或旧版 zip）。
 *
 * 构建期由 `moe.lolosia.keel.bundle` 摊平产出：
 * ```
 * bundle.json
 * plugins/<id>/plugin.json
 * plugins/<id>/lib/<target>/...
 * plugins/<id>/resources/...
 * ```
 * 运行期只在内存里打开，不落盘；单个条目 manifest 损坏只跳过该条目。
 */
class PluginBundle private constructor(
    /** 打开来源，用于日志；通常是可执行文件路径。 */
    val origin: String,
    private val classpath: Classpath,
    val entries: List<Entry>,
    /** bundle 默认的 HTTP 配置（来自 `bundle.json.http`）。 */
    val http: BundleHttpConfig,
) {

    /**
     * bundle 内的一个插件根。
     *
     * @property root 该插件在 bundle zip 内的目录，`plugins/<id>`
     */
    class Entry(
        val root: String,
        val manifest: KeelPackageManifest,
    ) {
        val id: String get() = manifest.id
    }

    /** 打开一个条目；返回的视图不落盘。 */
    fun open(entry: Entry): PluginPackage =
        BundlePluginPackage(classpath, entry.root, entry.manifest)

    companion object {

        /** 从已打开的内存 zip 建索引；找不到任何 `plugins` 条目的 `plugin.json` 时返回 null。 */
        fun open(classpath: Classpath, origin: String): PluginBundle? {
            val dirs = classpath.entries
                .filter { it.startsWith(PREFIX) && it.endsWith("/$MANIFEST_PATH") }
                .map { it.removeSuffix(MANIFEST_PATH).trimEnd('/') }
                .sorted()
            if (dirs.isEmpty()) return null

            val entries = mutableListOf<Entry>()
            val seen = mutableSetOf<String>()
            dirs.forEach { root ->
                val manifest = try {
                    PluginPackageReader.read(PrefixedClasspath(classpath, root))
                } catch (e: Exception) {
                    Log.warn("$origin!/$root: ${e.message}", tag = "Loader")
                    return@forEach
                }
                if (!seen.add(manifest.id)) {
                    Log.warn("$origin 内插件 id 重复：${manifest.id}（忽略 $root）", tag = "Loader")
                    return@forEach
                }
                entries += Entry(root, manifest)
            }
            if (entries.isEmpty()) return null
            return PluginBundle(origin, classpath, entries, readHttpConfig(classpath))
        }

        /** 读 `bundle.json.http`；缺失 / 解析失败按旧行为（总是启动、7191）。 */
        private fun readHttpConfig(classpath: Classpath): BundleHttpConfig {
            val bytes = classpath.read(INDEX_PATH)
                ?: return BundleHttpConfig(mode = BundleHttpConfig.MODE_ON)
            return try {
                val index = IndexJson.decodeFromString(BundleIndex.serializer(), bytes.decodeToString())
                index.http ?: BundleHttpConfig(mode = BundleHttpConfig.MODE_ON)
            } catch (e: Exception) {
                Log.warn("$INDEX_PATH 解析失败：${e.message}", tag = "Loader")
                BundleHttpConfig(mode = BundleHttpConfig.MODE_ON)
            }
        }

        private val IndexJson = Json { ignoreUnknownKeys = true }

        /**
         * 从可执行文件读取内嵌 bundle。
         *
         * 优先按 `KELB`（zstd）容器解析，旧产物 / `deflate` 模式仍是内存 zip。
         * 没有内嵌、或 trailer / 资源损坏时返回 null（Linux footer 在打开时已校验 CRC）。
         */
        fun openEmbedded(executablePath: String): PluginBundle? {
            val bytes = readEmbeddedPluginBundleBytes(executablePath) ?: return null
            val classpath = BundleArchiveClasspath.open(bytes) ?: ZipClasspath.open(bytes)
            return open(classpath, executablePath)
        }

        private const val INDEX_PATH = "bundle.json"
        private const val PREFIX = "plugins/"
        private const val MANIFEST_PATH = "plugin.json"
    }
}
