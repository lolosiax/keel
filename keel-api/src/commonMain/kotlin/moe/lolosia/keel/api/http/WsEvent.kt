package moe.lolosia.keel.api.http

import kotlinx.serialization.json.JsonElement

/**
 * 一条 WebSocket 事件。
 *
 * @property event 事件名；帧里没有 `event` 字段时为 `message`
 * @property data 帧里的 `data` 字段；文本帧不是 JSON 时保留为字符串
 */
data class WsEvent(
    val event: String,
    val data: JsonElement?,
)
