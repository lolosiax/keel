package moe.lolosia.keel.api.web

/**
 * 流式响应分块的无序列化线格式：1 字节标志 + 原始字节。
 *
 * - bit0：EOF；
 * - bit1：当前没有新数据（pending），Host 继续拉取。
 */
object HttpStreamWire {

    private const val FLAG_EOF: Int = 1
    private const val FLAG_PENDING: Int = 2

    fun encode(chunk: HttpStreamChunk): ByteArray {
        val out = ByteArray(chunk.bytes.size + 1)
        var flags = 0
        if (chunk.eof) flags = flags or FLAG_EOF
        if (chunk.pending) flags = flags or FLAG_PENDING
        out[0] = flags.toByte()
        chunk.bytes.copyInto(out, 1)
        return out
    }

    fun decode(payload: ByteArray): HttpStreamChunk {
        if (payload.isEmpty()) return HttpStreamChunk(eof = true)
        val flags = payload[0].toInt()
        return HttpStreamChunk(
            bytes = payload.copyOfRange(1, payload.size),
            eof = flags and FLAG_EOF != 0,
            pending = flags and FLAG_PENDING != 0,
        )
    }
}
