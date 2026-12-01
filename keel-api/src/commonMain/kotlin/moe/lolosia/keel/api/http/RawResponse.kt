package moe.lolosia.keel.api.http

/**
 * 一次原始响应的快照：状态码 + 响应头 + 完整字节。
 *
 * 供调用方自行解析不是 JSON 信封的响应。
 */
class RawResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
) {

    /** 按小写名字取响应头。 */
    fun header(name: String): String? = headers[name.lowercase()]
}
