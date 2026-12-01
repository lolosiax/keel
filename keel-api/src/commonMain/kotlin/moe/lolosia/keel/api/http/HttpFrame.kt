package moe.lolosia.keel.api.http

/**
 * 出站 HTTP 的无序列化帧：`1 字节标志 + 4 字节小端头长度 + 头（CBOR）+ 原始字节`。
 *
 * 大块内容一律走这里的原始字节段，**不进 CBOR**：kotlinx 的 CBOR 把 `ByteArray`
 * 编成整数数组（每个字节一个 CBOR 整数），K/N 上只有 ~1 MB/s，4 MiB 的块光编解码
 * 就要 7 秒以上。与入站请求体的 `HttpBodyWire`、流式响应的 `HttpStreamWire` 同一约定。
 */
object HttpFrame {

    /** 帧里带状态码 / 响应头 / 错误消息等控制字段。 */
    const val FLAG_HEAD: Int = 1

    /** 内容结束。 */
    const val FLAG_EOF: Int = 2

    /** 当前没有新数据，调用方稍后再拉。 */
    const val FLAG_PENDING: Int = 4

    /** 内容被 maxBytes 截断。 */
    const val FLAG_TRUNCATED: Int = 8

    /** 出错；头里的 message 是原因。 */
    const val FLAG_ERROR: Int = 16

    private const val HEADER_SIZE = 5

    /** 解出来的一帧。 */
    class Frame(
        val flags: Int,
        val meta: ByteArray,
        val body: ByteArray,
    ) {
        val head: Boolean get() = flags and FLAG_HEAD != 0
        val eof: Boolean get() = flags and FLAG_EOF != 0
        val pending: Boolean get() = flags and FLAG_PENDING != 0
        val truncated: Boolean get() = flags and FLAG_TRUNCATED != 0
        val error: Boolean get() = flags and FLAG_ERROR != 0
    }

    fun encode(flags: Int, meta: ByteArray = ByteArray(0), body: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(HEADER_SIZE + meta.size + body.size)
        out[0] = flags.toByte()
        out[1] = (meta.size and 0xFF).toByte()
        out[2] = ((meta.size shr 8) and 0xFF).toByte()
        out[3] = ((meta.size shr 16) and 0xFF).toByte()
        out[4] = ((meta.size shr 24) and 0xFF).toByte()
        meta.copyInto(out, HEADER_SIZE)
        body.copyInto(out, HEADER_SIZE + meta.size)
        return out
    }

    fun decode(payload: ByteArray): Frame {
        if (payload.size < HEADER_SIZE) return Frame(FLAG_EOF, ByteArray(0), ByteArray(0))
        val flags = payload[0].toInt()
        val metaSize = (payload[1].toInt() and 0xFF) or
            ((payload[2].toInt() and 0xFF) shl 8) or
            ((payload[3].toInt() and 0xFF) shl 16) or
            ((payload[4].toInt() and 0xFF) shl 24)
        if (metaSize < 0 || HEADER_SIZE + metaSize > payload.size) {
            return Frame(FLAG_EOF, ByteArray(0), ByteArray(0))
        }
        return Frame(
            flags = flags,
            meta = payload.copyOfRange(HEADER_SIZE, HEADER_SIZE + metaSize),
            body = payload.copyOfRange(HEADER_SIZE + metaSize, payload.size),
        )
    }
}
