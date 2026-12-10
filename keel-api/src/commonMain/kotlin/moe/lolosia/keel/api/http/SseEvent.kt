package moe.lolosia.keel.api.http

import kotlinx.serialization.json.JsonElement

/**
 * 一条 Server-Sent Events 事件。
 *
 * @property event 事件名；没有 `event:` 行时为 `message`
 * @property data `data:` 行解析后的 JSON；不是合法 JSON 时保留为字符串
 */
data class SseEvent(
    val event: String,
    val data: JsonElement?,
)
