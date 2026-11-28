package moe.lolosia.keel.plugins.ai.llm

import io.ktor.client.HttpClient
import io.ktor.client.engine.winhttp.WinHttp

/** Windows：系统自带 WinHTTP，不需要额外运行库。 */
internal actual fun createHttpClient(): HttpClient = HttpClient(WinHttp)
