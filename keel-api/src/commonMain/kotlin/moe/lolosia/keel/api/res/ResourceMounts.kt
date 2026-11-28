package moe.lolosia.keel.api.res

/**
 * 插件向 Host 注册只读文件挂载点。
 *
 * 相对路径映射到本插件命名空间 `"/res/<manifest-id>/<path>/"`，以 `/` 开头时按
 * 绝对路径使用。编程式挂载固定为 `files` 语义：没有 index，也不做 SPA 回退。
 * 需要 index / SPA 的静态站点请写在 `plugin.json.mounts` 里（`kind: "web"`）。
 *
 * 必须在 `onLoad` / `onEnable` 阶段调用，启用后统一随路由表一起上报。
 */
interface ResourceMounts {

    /**
     * @param path 例如 `"dynamic"` → `/res/<id>/dynamic/`；绝对 `/res/x/` 原样使用
     * @param resolver 逻辑路径到资源的映射
     * @param policy 鉴权与缓存策略；`auth = signed` 尚未启用，注册时会被拒绝
     */
    fun mount(
        path: String,
        resolver: ResourceResolver,
        policy: ResourcePolicy = ResourcePolicy(),
    )
}
