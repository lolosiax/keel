package moe.lolosia.keel.api.http

import kotlinx.coroutines.flow.Flow

/**
 * `multipart/form-data` 的字段与文件。
 *
 * 字段值随段内联发送；文件只带元信息与一个分块流，
 * 由 Host 边拉边写进连接，不整包进内存。
 */
class FormData(
    val fields: List<Field> = emptyList(),
    val files: List<File> = emptyList(),
) {

    /** 一个文本字段；同名多值按条数展开成多个 part。 */
    class Field(val name: String, val values: List<String>)

    /**
     * 一个文件 part。
     *
     * @property size 总字节数；未知为 -1（整个请求退化为 chunked）
     */
    class File(
        val name: String,
        val fileName: String,
        val contentType: String,
        val chunks: Flow<ByteArray>,
        val size: Long = -1,
    )

    val isEmpty: Boolean get() = fields.isEmpty() && files.isEmpty()
}
