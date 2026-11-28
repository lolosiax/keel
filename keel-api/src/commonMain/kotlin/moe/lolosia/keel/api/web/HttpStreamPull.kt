package moe.lolosia.keel.api.web

import kotlinx.serialization.Serializable

/**
 * Host 从插件拉取流式响应的一块。
 *
 * 同一个 subject 也用于关闭：Host 在客户端断开 / 写出结束后发最后一次，
 * 插件据此释放 Flow 与底层资源。
 */
@Serializable
data class HttpStreamPull(
    val streamId: String,
)
