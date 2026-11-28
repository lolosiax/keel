package moe.lolosia.keel.api.res

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 资源挂载的鉴权策略；默认必须显式声明公开。 */
@Serializable
enum class ResourceAuth {

    /** 不要求登录；适合前端静态资源。 */
    @SerialName("none")
    None,

    /** 必须登录；配置了 `ResourcePolicy.permission` 时还要有对应权限。 */
    @SerialName("required")
    Required,
}
