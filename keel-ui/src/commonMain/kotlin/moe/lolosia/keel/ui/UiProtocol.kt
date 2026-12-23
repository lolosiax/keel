package moe.lolosia.keel.ui

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray

/** 一次 UI RPC 调用；由页面侧生成代码构造，经 WebView 桥与插件路由转发。 */
@Serializable
data class UiCallRequest(
    val callId: String,
    val pluginId: String,
    val apiId: String,
    val method: String,
    val args: ByteArray = ByteArray(0),
)

/** UI RPC 错误信封。 */
@Serializable
data class UiError(
    val code: Int = -1,
    val message: String = "",
)

/** UI RPC 应答；[result] 是插件侧生成分发器编码后的业务返回值。 */
@Serializable
data class UiCallReply(
    val callId: String,
    val ok: Boolean,
    val result: ByteArray = ByteArray(0),
    val error: UiError? = null,
)

/** 插件 → 页面的单向推送事件（预留给后续 Flow / 状态订阅）。 */
@Serializable
data class UiEvent(
    val pluginId: String,
    val topic: String,
    val payload: ByteArray = ByteArray(0),
)

/** UI RPC 与页面注册共用一套 CBOR 编解码，页面侧与插件侧必须一致。 */
@OptIn(ExperimentalSerializationApi::class)
object UiWire {

    private val cbor = Cbor {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun <T> encode(serializer: KSerializer<T>, value: T): ByteArray =
        cbor.encodeToByteArray(serializer, value)

    fun <T> decode(serializer: KSerializer<T>, bytes: ByteArray): T =
        cbor.decodeFromByteArray(serializer, bytes)

    fun encodeRequest(request: UiCallRequest): ByteArray =
        encode(UiCallRequest.serializer(), request)

    fun decodeRequest(bytes: ByteArray): UiCallRequest =
        decode(UiCallRequest.serializer(), bytes)

    fun encodeReply(reply: UiCallReply): ByteArray =
        encode(UiCallReply.serializer(), reply)

    fun decodeReply(bytes: ByteArray): UiCallReply =
        decode(UiCallReply.serializer(), bytes)

    fun encodeEvent(event: UiEvent): ByteArray =
        encode(UiEvent.serializer(), event)

    fun decodeEvent(bytes: ByteArray): UiEvent =
        decode(UiEvent.serializer(), bytes)

    /** 编码业务参数；无参数时由调用方传空数组。 */
    fun <T> encodeArgs(serializer: KSerializer<T>, value: T): ByteArray =
        encode(serializer, value)

    /** 解码业务参数。 */
    fun <T> decodeArgs(serializer: KSerializer<T>, bytes: ByteArray): T =
        decode(serializer, bytes)
}

/** 页面侧与插件侧统一的异常类型。 */
open class UiException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** 当前环境没有可用的 WebView / RPC 传输。 */
class UiTransportUnavailableException(
    message: String = "当前环境没有可用的 UI 传输（需要 WebView2 或宿主桥）",
) : UiException(message)

/** 插件侧返回的业务错误。 */
class UiRemoteException(
    val code: Int,
    message: String,
) : UiException(message)

/** 协议层错误（应答 id 不匹配、载荷损坏等）。 */
class UiProtocolException(message: String, cause: Throwable? = null) : UiException(message, cause)

/** 插件侧没有注册对应的 API 或方法。 */
class UiUnknownMethodException(
    val apiId: String,
    val method: String,
) : UiException("未知的 UI API 方法：$apiId.$method")
