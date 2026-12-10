package moe.lolosia.keel.host.outbound

import io.ktor.client.*
import io.ktor.client.engine.winhttp.*

/** Windows：系统自带 WinHTTP，不需要额外运行库。 */
internal actual fun createOutboundClient(followRedirects: Boolean): HttpClient =
    HttpClient(WinHttp) { configureOutbound(followRedirects) }
