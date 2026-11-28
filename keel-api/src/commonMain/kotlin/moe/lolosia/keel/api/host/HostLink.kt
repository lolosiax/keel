package moe.lolosia.keel.api.host

import kotlinx.serialization.serializer
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.web.PermissionNode

/**
 * 插件 → Host 的通道。
 *
 * 请求和通知都走事件泵：Host 在**它自己的线程**上处理，插件只等待 correlation 配对的回包，
 * 不跨运行时传 Kotlin 对象或 continuation。
 */
interface HostLink {

    /**
     * 单向通知：at-most-once，不等待 Host 处理结果。
     *
     * @param subject [HostSubjects] 里的业务 subject
     */
    fun post(subject: Long, payload: ByteArray)

    /**
     * 请求 Host 并等待应答；只能在 Worker 线程调用。
     *
     * 等待期间会继续分发其它事件（与 `PublicApiBridge.call` 同一语义），
     * 默认超时 3s。
     *
     * @throws HostRequestException 超时、插件已停用或 Host 没有对应处理器
     */
    fun request(subject: Long, payload: ByteArray): ByteArray

    /**
     * 请求 Host 并挂起等待应答；可在任意插件线程调用。
     *
     * 与 [request] 语义相同，但等待期间只挂起协程、不阻塞线程；
     * 高频路径与大文件分块读取应优先用这个版本。
     */
    suspend fun requestAsync(subject: Long, payload: ByteArray): ByteArray

    /** 取 Host 聚合后的权限节点目录；阻塞等待应答。 */
    fun permissionCatalog(): List<PermissionNode> =
        ServiceWire.decode(
            serializer<PermissionCatalogReply>(),
            request(HostSubjects.PERMISSION_CATALOG, ByteArray(0)),
        ).nodes

    /** 让 Host 清掉认证缓存；`token` / `userId` 为空表示全部。 */
    fun invalidateAuthentication(token: String? = null, userId: String? = null) {
        post(
            HostSubjects.AUTH_INVALIDATE,
            ServiceWire.encode(
                serializer<InvalidateRequest>(),
                InvalidateRequest(userId = userId, token = token),
            ),
        )
    }

    /** 让 Host 清掉授权缓存；`userId` 为空表示全部。 */
    fun invalidateAuthorization(userId: String? = null) {
        post(
            HostSubjects.AUTHZ_INVALIDATE,
            ServiceWire.encode(
                serializer<InvalidateRequest>(),
                InvalidateRequest(userId = userId),
            ),
        )
    }

    /**
     * 向已登录用户的 SSE 连接广播一个事件。
     *
     * @param data 已经序列化好的 JSON 文本，原样写进 `data:` 行
     * @param permission 非空时只推给拥有该权限节点的用户
     * @param userId 非空时只推给该用户（插件自己负责确认调用者身份）
     */
    fun broadcastSse(
        event: String,
        data: String? = null,
        permission: String? = null,
        userId: String? = null,
    ) {
        post(
            HostSubjects.SSE_BROADCAST,
            ServiceWire.encode(
                serializer<SseBroadcastRequest>(),
                SseBroadcastRequest(
                    event = event,
                    data = data,
                    permission = permission,
                    userId = userId,
                ),
            ),
        )
    }
}
