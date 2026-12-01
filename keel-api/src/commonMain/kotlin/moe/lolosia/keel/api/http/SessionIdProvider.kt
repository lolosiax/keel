package moe.lolosia.keel.api.http

/**
 * 能从请求上下文里取出会话 id 的最小契约。
 *
 * 出站请求把它作为 `Authorization: Bearer` 透传；`keel` 的 Web 请求上下文
 * 可以用 `ctx.userId()` / 自己的 token 字段实现它，也可以直接传 `sessionId`。
 */
interface SessionIdProvider {

    val sessionId: String?
}
