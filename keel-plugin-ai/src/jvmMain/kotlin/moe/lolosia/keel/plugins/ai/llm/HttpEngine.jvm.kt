package moe.lolosia.keel.plugins.ai.llm

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO

/** JVM：CIO 引擎，纯 Kotlin 实现，不依赖本机 HTTP 库。 */
internal actual fun createHttpClient(): HttpClient = HttpClient(CIO)
