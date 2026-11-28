package moe.lolosia.keel.api.web

/**
 * 一个 `multipart/form-data` 部分。
 *
 * [bytes] 是该部分的原始内容（不含头部与分隔符）；文件上传时 [fileName] 非空。
 * 当前 API 会把每个部分读入内存，大文件请改用 [Context.bodyStream] 自行流式解析。
 */
class FormPart(
    val name: String?,
    val fileName: String?,
    val headers: Map<String, String>,
    val bytes: ByteArray,
) {

    /** `Content-Type` 头；没有时返回 null。 */
    val contentType: String?
        get() = headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value

    /** 按 UTF-8 解码，便于读取普通文本字段。 */
    fun text(): String = bytes.decodeToString()
}
