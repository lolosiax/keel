package moe.lolosia.keel.plugins.ai.llm

import io.ktor.client.HttpClient
import io.ktor.client.engine.curl.Curl

/** Linux：libcurl（K/N cinterop），运行时需要系统安装 libcurl。 */
internal actual fun createHttpClient(): HttpClient = HttpClient(Curl)
