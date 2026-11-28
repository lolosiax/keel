package moe.lolosia.keel.api.res

import kotlinx.serialization.Serializable

/**
 * 一个资源 / 站点挂载点的策略。
 *
 * @property auth 默认 `none`：静态资源会被浏览器的 `<img>` / `<script>` 直接引用，
 *   默认鉴权会让它们全部不可用；需要保护的内容显式写 `bearer`
 * @property permission 非空时在登录之后继续校验权限节点
 * @property cacheControl 写进响应的 `Cache-Control`；留空表示不发该头
 */
@Serializable
data class ResourcePolicy(
    val auth: ResourceAuth = ResourceAuth.None,
    val permission: String? = null,
    val cacheControl: String = "no-cache",
)
