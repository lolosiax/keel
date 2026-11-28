package moe.lolosia.keel.api.web

/**
 * 解析当前请求的 `multipart/form-data` 请求体。
 *
 * 总大小受 [maxBytes] 限制（默认 16 MiB），每个 part 的内容以 [FormPart.bytes] 返回。
 * 大文件上传请改用 [bodyStream] 自行流式解析，避免一次性读入内存。
 *
 * @throws ApiException 不是 multipart 请求（400）或请求体超限（413）
 */
suspend fun Context.multipart(maxBytes: Int = DEFAULT_MULTIPART_BYTES): List<FormPart> {
    val boundary = MultipartParser.boundaryOf(header("Content-Type"))
        ?: throw ApiException(400, "不是 multipart/form-data 请求")
    return MultipartParser.parse(bodyBytes(maxBytes), boundary)
}

/** [Context.multipart] 的默认上限：16 MiB。 */
private const val DEFAULT_MULTIPART_BYTES: Int = 16 * 1024 * 1024
