package moe.lolosia.keel.host.outbound

import io.ktor.client.HttpClient

/**
 * JVM 调试 Host 的出站客户端。
 *
 * 出站 HTTP 还没接入调试回路（插件侧的 `ctx.http` 也尚未实现）；
 * 真正调用到这里时给明确的错误，而不是静默降级。
 */
internal actual fun createOutboundClient(followRedirects: Boolean): HttpClient =
    throw UnsupportedOperationException("JVM 调试 Host 尚未接入出站 HTTP")
