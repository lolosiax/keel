package moe.lolosia.keel.api.http

import kotlinx.serialization.Serializable

/**
 * 一次出站 WebSocket 建连。
 *
 * @property url `ws` / `wss` 完整地址
 * @property headers 握手请求头；`Host` / `Connection` / `Upgrade` 由引擎负责
 * @property timeoutMillis 握手超时；`0` 表示不限制
 */
@Serializable
data class WebSocketRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val timeoutMillis: Long = 30_000,
)
