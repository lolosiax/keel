package moe.lolosia.keel.api.share

/**
 * 共享流的一次拉取结果。
 *
 * - [bytes]：原始字节；泛型流的元素已由 owner 编成 `List<T>` 的 CBOR 载荷；
 * - [eof]：流已经结束；
 * - [pending]：等待超时、暂时没有新数据，调用方可以继续拉取。
 */
class SharedStreamChunk(
    val bytes: ByteArray = ByteArray(0),
    val eof: Boolean = false,
    val pending: Boolean = false,
)
