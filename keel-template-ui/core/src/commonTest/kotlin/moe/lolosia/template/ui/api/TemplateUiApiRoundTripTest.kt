package moe.lolosia.template.ui.api

import kotlinx.coroutines.test.runTest
import moe.lolosia.keel.ui.KeelUiClient
import moe.lolosia.keel.ui.LocalUiTransport
import moe.lolosia.keel.ui.UiRpcRouter
import kotlin.test.Test
import kotlin.test.assertEquals

class TemplateUiApiRoundTripTest {

    @Test
    fun generatedProxyAndDispatcherRoundTrip() = runTest {
        var count = 0
        val impl = object : TemplateUiApi {
            override suspend fun state(): TemplateState = TemplateState("t", count)

            override suspend fun echo(request: TemplateEchoRequest): TemplateEchoReply {
                count += 1
                return TemplateEchoReply(request.message, request.message.length)
            }

            override suspend fun ping(): String = "pong"

            override suspend fun reset() {
                count = 0
            }
        }
        val router = UiRpcRouter(pluginId = "template-ui")
        router.register(TemplateUiDispatcher(impl))
        val client = KeelUiClient(LocalUiTransport(router), pluginId = "template-ui")
        val api: TemplateUiApi = TemplateUiProxy(client)

        assertEquals(0, api.state().count)
        assertEquals("hello/5", api.echo(TemplateEchoRequest("hello")).let { "${it.message}/${it.length}" })
        assertEquals(1, api.state().count)
        assertEquals("pong", api.ping())
        api.reset()
        assertEquals(0, api.state().count)
    }
}
