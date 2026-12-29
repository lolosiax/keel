package moe.lolosia.keel.classpath.full

import moe.lolosia.keel.classpath.*
import kotlin.concurrent.*

/**
 * Host 侧注册表实现（JVM 调试版）。
 *
 * 与 Native 版语义一致；`.keel` / jar 的读取由 JVM 的 `FileZipClasspath` 完成。
 */
class DefaultClasspathRegistry(
    override val host: Classpath,
) : ClasspathRegistry {

    private class State(
        val entry: PluginClasspathEntry,
        val generation: Long,
        val classpath: Classpath,
    )

    private var nextGeneration: Long = 1

    @Volatile
    private var states: Map<String, State> = emptyMap()

    override fun register(entry: PluginClasspathEntry): ClasspathRef {
        require(entry.pluginId.isNotBlank()) { "pluginId 不能为空" }
        require(entry.classpath != null || entry.keelPath.isNotBlank()) {
            "keelPath 与 classpath 至少提供一个"
        }

        val classpath = entry.classpath
            ?: FileZipClasspath.open(entry.keelPath, entry.resourcesPrefix)
        val generation = nextGeneration++
        val state = State(entry, generation, classpath)

        states = states + (entry.pluginId to state)
        return refOf(entry.pluginId, state)
    }

    override fun unregister(pluginId: String) {
        states = states - pluginId
    }

    override fun get(pluginId: String): ClasspathRef? {
        val state = states[pluginId] ?: return null
        return refOf(pluginId, state)
    }

    private fun refOf(pluginId: String, state: State): ClasspathRef =
        GuardedClasspath(
            pluginId = pluginId,
            generation = state.generation,
            isCurrent = {
                states[pluginId].let { current ->
                    current != null && current.generation == state.generation
                }
            },
            delegate = state.classpath,
        )
}
