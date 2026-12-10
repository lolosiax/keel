package moe.lolosia.keel.api.http

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.wire.BinaryFrame

/** 插件 → Host：建立一条出站 WebSocket。 */
@Serializable
data class HttpWsOpenRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val timeoutMillis: Long = 30_000,
)

/** Host → 插件：连接已登记，后续用 [streamId] 收发。 */
@Serializable
data class HttpWsOpenReply(val streamId: String)

/**
 * 一个 WebSocket 帧；[text] 为 false 时按二进制处理。
 *
 * 线格式见 [HttpWsPullWire] / [HttpWsSendWire]：帧内容走原始字节段。
 */
data class HttpWsFrame(
    val text: Boolean = true,
    val data: ByteArray = ByteArray(0),
)

/** 插件 → Host：拉取下行帧；Host 无数据时最长等待后回 `pending`。 */
@Serializable
data class HttpWsPullRequest(val streamId: String)

/**
 * Host → 插件：一批下行帧；[eof] 表示连接已关闭。
 *
 * 线格式见 [HttpWsPullWire]：每帧只把 (text, size) 进 CBOR 头，内容按序拼接在原始字节段。
 */
data class HttpWsPullReply(
    val frames: List<HttpWsFrame> = emptyList(),
    val eof: Boolean = false,
    val pending: Boolean = false,
    val error: Boolean = false,
    val message: String = "",
)

/**
 * 插件 → Host：发送一个帧（连接未建立时入队等连接）。
 *
 * 线格式见 [HttpWsSendWire]：streamId / text 进 CBOR 头，内容走原始字节段。
 */
data class HttpWsSendRequest(
    val streamId: String,
    val frame: HttpWsFrame,
)

/** 插件 → Host：主动关闭出站 WebSocket。 */
@Serializable
data class HttpWsCloseRequest(
    val streamId: String,
    val code: Int = 1000,
    val reason: String = "",
)

/**
 * [HttpWsPullReply] 的线格式。
 *
 * 每帧只把 `(text, size)` 进 CBOR 头，帧内容按序拼接在原始字节段——大帧进 CBOR
 * 在 K/N 上只有 ~1 MB/s（见 [BinaryFrame]）。绝大多数拉取只有 0 / 1 帧。
 */
object HttpWsPullWire {

    @Serializable
    internal data class FrameMeta(val text: Boolean, val size: Int)

    @Serializable
    internal data class Meta(
        val eof: Boolean = false,
        val pending: Boolean = false,
        val error: Boolean = false,
        val message: String = "",
        val frames: List<FrameMeta> = emptyList(),
    )

    fun encode(reply: HttpWsPullReply): ByteArray {
        val meta = ServiceWire.encode(
            Meta.serializer(),
            Meta(
                eof = reply.eof,
                pending = reply.pending,
                error = reply.error,
                message = reply.message,
                frames = reply.frames.map { FrameMeta(it.text, it.data.size) },
            ),
        )
        val body = when (reply.frames.size) {
            0 -> ByteArray(0)
            1 -> reply.frames[0].data
            else -> {
                val out = ByteArray(reply.frames.sumOf { it.data.size })
                var offset = 0
                reply.frames.forEach { frame ->
                    frame.data.copyInto(out, offset)
                    offset += frame.data.size
                }
                out
            }
        }
        return BinaryFrame.encode(0, meta, body)
    }

    fun decode(payload: ByteArray): HttpWsPullReply {
        val frame = BinaryFrame.decode(payload)
        val meta = if (frame.meta.isEmpty()) {
            Meta()
        } else {
            ServiceWire.decode(Meta.serializer(), frame.meta)
        }
        val frames = ArrayList<HttpWsFrame>(meta.frames.size)
        var offset = 0
        meta.frames.forEach { item ->
            val data = if (item.size == 0) {
                ByteArray(0)
            } else {
                frame.body.copyOfRange(offset, offset + item.size)
            }
            frames += HttpWsFrame(text = item.text, data = data)
            offset += item.size
        }
        return HttpWsPullReply(
            frames = frames,
            eof = meta.eof,
            pending = meta.pending,
            error = meta.error,
            message = meta.message,
        )
    }
}

/** [HttpWsSendRequest] 的线格式：streamId / text 进 CBOR 头，帧内容走原始字节段。 */
object HttpWsSendWire {

    @Serializable
    internal data class Meta(val streamId: String, val text: Boolean)

    fun encode(request: HttpWsSendRequest): ByteArray {
        val meta = ServiceWire.encode(
            Meta.serializer(),
            Meta(streamId = request.streamId, text = request.frame.text),
        )
        return BinaryFrame.encode(0, meta, request.frame.data)
    }

    fun decode(payload: ByteArray): HttpWsSendRequest {
        val frame = BinaryFrame.decode(payload)
        val meta = ServiceWire.decode(Meta.serializer(), frame.meta)
        return HttpWsSendRequest(
            streamId = meta.streamId,
            frame = HttpWsFrame(text = meta.text, data = frame.body),
        )
    }
}
