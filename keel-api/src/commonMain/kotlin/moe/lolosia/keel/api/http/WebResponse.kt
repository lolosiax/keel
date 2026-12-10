package moe.lolosia.keel.api.http

import kotlinx.coroutines.flow.Flow

/**
 * 出站请求的应答。
 *
 * [body] 是惰性流：只有被收集时才继续读远端；取消收集会关闭连接。
 * 收集结束后用 [truncated] 判断响应体是否被 [WebRequest.maxBytes] 截断。
 */
interface WebResponse {

    val status: Int

    val headers: Map<String, String>

    /** 响应体分块；空响应体时流为空。 */
    val body: Flow<ByteArray>

    /** 响应体是否因超过 [WebRequest.maxBytes] 被截断。 */
    val truncated: Boolean

    /** 关闭远端流；可重复调用。 */
    fun close()
}
