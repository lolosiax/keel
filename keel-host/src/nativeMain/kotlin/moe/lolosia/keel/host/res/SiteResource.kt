package moe.lolosia.keel.host.res

import moe.lolosia.keel.api.res.Resource

/**
 * 站点请求最终命中的资源。
 *
 * [lookupName] 是实际读取的逻辑名：SPA 回退时是 index，而不是 URL 路径；
 * Content-Type 与日志都按它决定。
 */
internal class SiteResource(
    val resource: Resource,
    val lookupName: String,
)
