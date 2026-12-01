package moe.lolosia.keel.host.outbound

import io.ktor.client.*
import io.ktor.client.plugins.websocket.*

/**
 * 创建 Host 的出站客户端。
 *
 * 引擎按目标平台选择：Windows 用系统 WinHTTP，Linux 用 libcurl；
 * 两者都自带 TLS 与 WebSocket 能力（Linux 运行时需要系统 libcurl）。
 */
internal expect fun createOutboundClient(followRedirects: Boolean = true): HttpClient

/** 所有出站客户端共用的配置：状态码由调用方判定，并启用 WebSocket。 */
internal fun HttpClientConfig<*>.configureOutbound(followRedirects: Boolean) {
    expectSuccess = false
    this.followRedirects = followRedirects
    install(WebSockets)
}
