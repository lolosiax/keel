package moe.lolosia.template.ui

import moe.lolosia.template.ui.api.TemplateEchoReply
import moe.lolosia.template.ui.api.TemplateEchoRequest
import moe.lolosia.template.ui.api.TemplateState
import moe.lolosia.template.ui.api.TemplateUiApi

/** 浏览器开发模式 / 无 WebView 时的内存实现；与插件侧接口保持同一份契约。 */
class MockTemplateUiApi : TemplateUiApi {

    private var count = 0

    override suspend fun state(): TemplateState = TemplateState(
        title = "Template UI (mock)",
        count = count,
    )

    override suspend fun echo(request: TemplateEchoRequest): TemplateEchoReply =
        TemplateEchoReply(message = request.message, length = request.message.length)

    override suspend fun ping(): String = "pong (mock)"

    override suspend fun reset() {
        count = 0
    }
}
