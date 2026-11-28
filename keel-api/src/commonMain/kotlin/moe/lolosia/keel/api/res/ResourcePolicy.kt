package moe.lolosia.keel.api.res

import kotlinx.serialization.Serializable

/**
 * 一个资源挂载点的策略。
 *
 * @property auth 默认 `required`：公开资源必须显式写 `none`，避免配置遗漏变成全公开
 * @property permission 非空时在登录之后继续校验权限节点
 * @property cacheControl 写进响应的 `Cache-Control`；留空表示不发该头
 */
@Serializable
data class ResourcePolicy(
    val auth: ResourceAuth = ResourceAuth.Required,
    val permission: String? = null,
    val cacheControl: String = "no-cache",
)
