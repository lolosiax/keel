package moe.lolosia.keel.ui

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private class EchoHandler : UiApiHandler {
    override val apiId: String = "echo"

    override suspend fun dispatch(method: String, args: ByteArray): ByteArray = when (method) {
        "upper" -> args.decodeToString().uppercase().encodeToByteArray()
        "fail" -> throw IllegalStateException("boom")
        else -> throw UiUnknownMethodException(apiId, method)
    }
}

class KeelUiLocalTest {

    @Test
    fun localRoundTripAndErrors() = runTest {
        val router = UiRpcRouter(pluginId = "demo")
        router.register(EchoHandler())
        val client = KeelUiClient(LocalUiTransport(router), pluginId = "demo")

        val reply = client.callRaw("echo", "upper", "keel".encodeToByteArray())
        assertEquals("KEEL", reply.decodeToString())

        val remote = assertFailsWith<UiRemoteException> {
            client.callRaw("echo", "fail")
        }
        assertEquals("boom", remote.message)

        val unknown = assertFailsWith<UiRemoteException> {
            client.callRaw("echo", "missing")
        }
        assertEquals(500, unknown.code)
    }
}
