package moe.lolosia.keel.plugins.hello

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.onWorker
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.PublicApiBridge
import moe.lolosia.keel.api.share.PublicApiKey

private const val HELLO_API_TYPE_ID = "moe.lolosia.keel.plugins.hello.HelloApi"

/** JVM 侧的自检代理：走 `PublicApiBridge`，验证单例查找与本地分发。 */
private class SelfCheckHelloApi(private val handle: Long) : HelloApi {

    override fun greet(name: String): String = ServiceWire.decode(
        String.serializer(),
        PublicApiBridge.call(
            handle,
            HELLO_API_TYPE_ID,
            "greet",
            ServiceWire.encode(String.serializer(), name),
        ),
    )

    override suspend fun echo(text: String): String = ServiceWire.decode(
        String.serializer(),
        PublicApiBridge.call(
            handle,
            HELLO_API_TYPE_ID,
            "echo",
            ServiceWire.encode(String.serializer(), text),
        ),
    )
}

/**
 * JVM 调试回路里的服务自检。
 *
 * 跳过 Native 的 C 句柄表自检，只验证 `@PublicApi` 单例查找与本地分发。
 */
internal actual fun checkHelloService(context: PluginContext) {
    val api = context.publicApi.requireInstance(PublicApiKey(HELLO_API_TYPE_ID)) {
        SelfCheckHelloApi(it)
    }
    Log.info("服务自检：${api.greet("service-check")}")
    runBlocking {
        Log.info("服务自检（suspend）：${api.echo("service-check")}")
    }

    context.scheduler.schedule(250) {
        val nodes = runBlocking { context.onWorker { context.host.permissionCatalog() } }
        Log.info("权限目录自检：${nodes.size} 个节点 ${nodes.joinToString { it.node }}")
        context.host.invalidateAuthorization()
    }
}
