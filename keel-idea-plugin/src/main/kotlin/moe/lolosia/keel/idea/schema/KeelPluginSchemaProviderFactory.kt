package moe.lolosia.keel.idea.schema

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.jetbrains.jsonSchema.extension.JsonSchemaFileProvider
import com.jetbrains.jsonSchema.extension.JsonSchemaProviderFactory
import com.jetbrains.jsonSchema.extension.SchemaType
import com.jetbrains.jsonSchema.impl.JsonSchemaVersion
import moe.lolosia.keel.idea.KeelPluginDiscovery

/**
 * 把 keel-api 里的 `keel/plugin.schema.json` 绑定到插件工程的 `plugin.json`。
 *
 * 通过 JSON 插件的 `JavaScript.JsonSchema.ProviderFactory` 注册一个只在 Keel
 * 插件工程里可用的 provider，随后由 JSON 插件自己提供：
 * - 键 / 值补全：schema 的 properties / enum / default
 * - 悬浮文档：每个属性的 description
 * - 校验：类型错误标红，未知键标黄（additionalProperties = false）
 * - Ctrl+点击：由 JSON 插件的 GotoDeclarationHandler 跳到 schema 里的定义
 *
 * schema 优先取自工程依赖的 keel-api（klib / metadata jar 里的
 * `default/resources/keel/plugin.schema.json`），这样跟插件协议的版本一致；
 * 只有依赖里找不到时才回落到本插件自带的副本。
 */
class KeelPluginSchemaProviderFactory : JsonSchemaProviderFactory, DumbAware {

    override fun getProviders(project: Project): List<JsonSchemaFileProvider> =
        if (project.isDisposed) emptyList() else listOf(KeelPluginSchemaProvider(project))

    private class KeelPluginSchemaProvider(private val project: Project) : JsonSchemaFileProvider {

        override fun isAvailable(file: VirtualFile): Boolean {
            if (file.name != MANIFEST_NAME || !file.isInLocalFileSystem) return false
            return runCatching { KeelPluginDiscovery.findPluginProject(file) != null }
                .getOrDefault(false)
        }

        override fun getName(): String = "Keel 插件清单（plugin.json）"

        override fun getSchemaFile(): VirtualFile? =
            KeelPluginSchemaCache.getInstance(project).schemaFile() ?: bundledSchema()

        override fun getSchemaType(): SchemaType = SchemaType.schema

        override fun getSchemaVersion(): JsonSchemaVersion = JsonSchemaVersion.SCHEMA_7
    }

    private companion object {
        const val MANIFEST_NAME = "plugin.json"
        const val SCHEMA_RESOURCE = "/keel/plugin.schema.json"

        /** 工程依赖里没有 keel-api（或尚未同步）时的兜底副本。 */
        fun bundledSchema(): VirtualFile? =
            JsonSchemaProviderFactory.getResourceFile(
                KeelPluginSchemaProvider::class.java,
                SCHEMA_RESOURCE,
            )
    }
}
