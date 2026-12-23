package moe.lolosia.keel.ui

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * WebView 外层桥信封：承载在 `postMessage` 字符串上的通用帧。
 *
 * 壳 / helper 只按 `type` 与 `id` 转发，不解析 base64 内的 CBOR 业务载荷，
 * 因此不会把任何插件方法写进 C++。
 *
 * @property type `rpc` / `reply` / `shell.ready` / `shell.pages` / `event`
 * @property id 外层请求 id（用于 `rpc` ↔ `reply` 配对）
 * @property payload base64 编码的字节（RPC 请求 / 应答或 UTF-8 JSON）
 * @property error 外层错误文本（框架级错误）
 */
@Serializable
data class UiWebViewEnvelope(
    val keelUi: Int = 1,
    val type: String,
    val id: Long = 0,
    val payload: String = "",
    val error: String? = null,
)

/** 页面侧与 WebView 壳插件共用的外层 JSON 信封编解码。 */
object UiWebViewCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(envelope: UiWebViewEnvelope): String = json.encodeToString(envelope)

    fun decode(text: String): UiWebViewEnvelope? = runCatching {
        json.decodeFromString<UiWebViewEnvelope>(text)
    }.getOrNull()

    fun rpc(id: Long, payload: ByteArray): UiWebViewEnvelope = UiWebViewEnvelope(
        type = "rpc",
        id = id,
        payload = UiBase64.encode(payload),
    )

    fun reply(id: Long, payload: ByteArray): UiWebViewEnvelope = UiWebViewEnvelope(
        type = "reply",
        id = id,
        payload = UiBase64.encode(payload),
    )

    fun shellReady(): UiWebViewEnvelope = UiWebViewEnvelope(type = "shell.ready", id = 0)

    fun shellPages(payloadJson: ByteArray): UiWebViewEnvelope = UiWebViewEnvelope(
        type = "shell.pages",
        id = 0,
        payload = UiBase64.encode(payloadJson),
    )
}
