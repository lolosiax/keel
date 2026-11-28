package moe.lolosia.keel.api.res

/**
 * 插件向 Host 注册资源挂载点。
 *
 * `prefix` 是相对本插件命名空间 `"/res/<manifest-id>/"` 的路径；
 * 以 `/` 开头时按绝对路径解释，但必须落在 `/res/` 下，且不能与已有挂载重复。
 * 必须在 `onLoad` / `onEnable` 阶段调用，启用后统一随路由表一起上报。
 */
interface ResourceMounts {

    /**
     * @param prefix 例如 `"web"` → `/res/<id>/web/`；传 `""` 表示插件资源根
     * @param resolver 逻辑路径到资源的映射
     * @param policy 鉴权与缓存策略
     */
    fun mount(
        prefix: String,
        resolver: ResourceResolver,
        policy: ResourcePolicy = ResourcePolicy(),
    )
}
