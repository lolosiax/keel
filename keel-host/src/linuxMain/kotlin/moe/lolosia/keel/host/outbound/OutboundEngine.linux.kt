package moe.lolosia.keel.host.outbound

import io.ktor.client.*
import io.ktor.client.engine.curl.*

/** Linux：libcurl（K/N cinterop），运行机需要安装 `libcurl.so.4`。 */
internal actual fun createOutboundClient(followRedirects: Boolean): HttpClient =
    HttpClient(Curl) { configureOutbound(followRedirects) }
