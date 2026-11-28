package moe.lolosia.keel.api.host

/**
 * 流式请求体分块的无序列化线格式：1 字节标志 + 原始字节。
 *
 * - bit0：EOF；
 * - 其余位保留。
 *
 * 大块二进制走 CBOR 会在 K/N 上产生明显开销，这里用近似 memcpy 的布局。
 */
object HttpBodyWire {

    private const val FLAG_EOF: Int = 1

    fun encode(bytes: ByteArray, eof: Boolean): ByteArray {
        val out = ByteArray(bytes.size + 1)
        out[0] = if (eof) FLAG_EOF.toByte() else 0
        bytes.copyInto(out, 1)
        return out
    }

    fun decode(payload: ByteArray): HttpBodyReply {
        if (payload.isEmpty()) return HttpBodyReply(eof = true)
        val flags = payload[0].toInt()
        return HttpBodyReply(
            bytes = payload.copyOfRange(1, payload.size),
            eof = flags and FLAG_EOF != 0,
        )
    }
}
