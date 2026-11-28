package moe.lolosia.keel.api.share

/**
 * 共享流分块的无序列化线格式：1 字节标志 + 原始字节。
 *
 * - bit0：EOF；
 * - bit1：当前没有新数据（pending）。
 *
 * 与 `HttpStreamWire` 同构；泛型流的一个分块里已经是 `List<T>` 的 CBOR 载荷，
 * 不再额外套一层序列化。
 */
object SharedStreamWire {

    private const val FLAG_EOF: Int = 1
    private const val FLAG_PENDING: Int = 2

    fun encode(chunk: SharedStreamChunk): ByteArray {
        val out = ByteArray(chunk.bytes.size + 1)
        var flags = 0
        if (chunk.eof) flags = flags or FLAG_EOF
        if (chunk.pending) flags = flags or FLAG_PENDING
        out[0] = flags.toByte()
        chunk.bytes.copyInto(out, 1)
        return out
    }

    fun decode(payload: ByteArray): SharedStreamChunk {
        if (payload.isEmpty()) return SharedStreamChunk(eof = true)
        val flags = payload[0].toInt()
        return SharedStreamChunk(
            bytes = payload.copyOfRange(1, payload.size),
            eof = flags and FLAG_EOF != 0,
            pending = flags and FLAG_PENDING != 0,
        )
    }
}
