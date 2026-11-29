package moe.lolosia.keel.api.host

/**
 * 流式请求体分块的无序列化线格式：1 字节标志 + 原始字节。
 *
 * - bit0：EOF；
 * - bit1：PENDING（请求体仍在接收，本次没有数据）；
 * - 其余位保留。
 *
 * 大块二进制走 CBOR 会在 K/N 上产生明显开销，这里用近似 memcpy 的布局。
 */
object HttpBodyWire {

    private const val FLAG_EOF: Int = 1
    private const val FLAG_PENDING: Int = 2

    fun encode(bytes: ByteArray, eof: Boolean, pending: Boolean = false): ByteArray {
        val out = ByteArray(bytes.size + 1)
        out[0] = ((if (eof) FLAG_EOF else 0) or (if (pending) FLAG_PENDING else 0)).toByte()
        bytes.copyInto(out, 1)
        return out
    }

    fun decode(payload: ByteArray): HttpBodyReply {
        if (payload.isEmpty()) return HttpBodyReply(eof = true)
        val flags = payload[0].toInt()
        return HttpBodyReply(
            bytes = payload.copyOfRange(1, payload.size),
            eof = flags and FLAG_EOF != 0,
            pending = flags and FLAG_PENDING != 0,
        )
    }
}
