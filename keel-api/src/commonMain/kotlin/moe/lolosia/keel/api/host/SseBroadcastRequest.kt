package moe.lolosia.keel.api.host

import kotlinx.serialization.Serializable

/**
 * SSE 广播通知的载荷。
 *
 * [data] 是已经序列化好的 JSON 文本（`null` 时前端收到字面量 `null`），Host 原样写进
 * `data:` 行，不解析内容；[userId] 非空时只推给该用户的连接，[permission] 非空时
 * 再用这个权限节点过滤，只推给拥有该节点的已登录连接。
 */
@Serializable
data class SseBroadcastRequest(
    val event: String,
    val data: String? = null,
    val permission: String? = null,
    val userId: String? = null,
)
