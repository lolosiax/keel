package moe.lolosia.keel.api.res

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 资源 / 站点挂载的鉴权策略；默认不鉴权。 */
@Serializable
enum class ResourceAuth {

    /** 不做任何鉴权；静态站点、公开资源与 `<img>` 直接引用的文件都用这个。 */
    @SerialName("none")
    None,

    /**
     * 要求 `Authorization: Bearer <token>`，供 fetch / 原生客户端使用。
     *
     * 不使用 Cookie：前后端经常跨域，Cookie 在多数部署里不可用。
     */
    @SerialName("bearer")
    Bearer,

    /** 短时签名 URL（预留）。当前版本注册阶段直接拒绝，尚未实现签名校验。 */
    @SerialName("signed")
    Signed,
}
