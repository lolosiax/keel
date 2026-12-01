package moe.lolosia.keel.api.http

import kotlinx.coroutines.flow.Flow

/**
 * 出站请求体。
 *
 * 只有 [Bytes] 会把内容一次性放进内存；[Chunks] 与 [Form] 里的文件按块发往 Host，
 * Host 每写完一块才回执，插件不会把整个文件读进内存，也不会无界堆积。
 */
sealed interface HttpBody {

    /** 没有请求体。 */
    data object Empty : HttpBody

    /** 内存字节；只适合小体量（JSON、短文本）。 */
    class Bytes(val bytes: ByteArray) : HttpBody

    /** 单段流式内容，如一个 JSON 序列化器或一个文件。 */
    class Chunks(val chunks: Flow<ByteArray>) : HttpBody

    /** `multipart/form-data`：字段内联，文件流式。 */
    class Form(val data: FormData) : HttpBody
}
