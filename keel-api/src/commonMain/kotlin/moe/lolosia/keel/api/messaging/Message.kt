package moe.lolosia.keel.api.messaging

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.wire.BinaryFrame

/**
 * 跨插件消息。载荷是紧凑二进制（Protobuf / CBOR），不走 JSON。
 *
 * Host 只负责按 [target] 路由，不解释 [channel] 与 [payload]；
 * 两个插件之间的协议由 channel 约定，版本不匹配时由接收方自己拒绝。
 *
 * 线格式见 [MessageWire]：控制字段进 CBOR 头，[payload] 走原始字节段。
 *
 * @property target 目标插件的 manifest id（`plugin.json` 的 `id`）
 * @property channel 自由字符串，由收发双方约定；Host 原样透传
 * @property payload 原始字节；CBOR / 纯文本都行
 * @property source 接收方看到的发送方 manifest id；发送方留空，由 Host 填写
 */
data class Message(
    val target: String,
    val channel: String,
    val payload: ByteArray,
    val source: String = "",
)

/** [Message] 的控制字段；载荷走原始字节段。 */
@Serializable
internal data class MessageMeta(
    val target: String,
    val channel: String,
    val source: String = "",
)

/**
 * [Message] 的线格式。
 *
 * `target` / `channel` / `source` 进 CBOR 头，[Message.payload] 走原始字节段——
 * 载荷可能很大，进 CBOR 在 K/N 上只有 ~1 MB/s（见 [BinaryFrame]）。
 */
object MessageWire {

    fun encode(message: Message): ByteArray {
        val meta = ServiceWire.encode(
            MessageMeta.serializer(),
            MessageMeta(message.target, message.channel, message.source),
        )
        return BinaryFrame.encode(0, meta, message.payload)
    }

    fun decode(payload: ByteArray): Message {
        val frame = BinaryFrame.decode(payload)
        val meta = ServiceWire.decode(MessageMeta.serializer(), frame.meta)
        return Message(
            target = meta.target,
            channel = meta.channel,
            payload = frame.body,
            source = meta.source,
        )
    }
}
