package moe.lolosia.keel.plugins.image

import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.Plugin
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.annotation.KeelPluginMain

/**
 * 图片服务插件。
 *
 * 具体能力由 `@Singleton` 的 [ImageServiceImpl] 提供；本类只保留生命周期日志。
 */
@KeelPluginMain
class ImagePlugin : Plugin {

    private lateinit var context: PluginContext

    override fun onLoad(context: PluginContext) {
        this.context = context
        Log.info("loaded ${context.metadata.id}", tag = "Image")
    }

    override fun onEnable() {
        Log.info("enabled dataDir=${context.dataDir}", tag = "Image")
    }

    override fun onDisable() {
        Log.info("disabled", tag = "Image")
    }
}
