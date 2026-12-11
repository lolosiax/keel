package moe.lolosia.keel.plugins.ai

import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.Plugin
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.annotation.KeelPluginMain

/**
 * `ai` 插件的生命周期入口。
 *
 * 注解路由由 `keel-router-ksp` 生成（`AiController`），`@PublicApi` 服务由
 * `keel-plugin-ksp` 注册为本插件的公开单例；这里只做启动时的幂等建表。
 */
@KeelPluginMain
class AiPlugin : Plugin {

    override fun onLoad(context: PluginContext) {
        Schema.apply()
        AiTools.registerAll(generatedTools())
        Log.info("loaded ai（工具 ${AiTools.all().size} 个）", tag = "AI")
    }

    override fun onEnable() {
        Log.info("ai enabled", tag = "AI")
    }

    override fun onDisable() {
        Log.info("ai disabled", tag = "AI")
    }
}
