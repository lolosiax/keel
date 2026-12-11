package moe.lolosia.keel.host.outbound

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO

/**
 * JVM 调试 Host 的出站客户端。
 *
 * Native 各目标用系统引擎（WinHTTP / libcurl），JVM 统一用 Ktor CIO；
 * 状态码判定与 WebSocket 配置共用 [configureOutbound]。
 */
internal actual fun createOutboundClient(followRedirects: Boolean): HttpClient =
    HttpClient(CIO) {
        configureOutbound(followRedirects)
    }
