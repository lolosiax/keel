package moe.lolosia.keel.host.res

/** 挂载点的服务方式。 */
internal enum class SiteKind {

    /** 纯静态文件：没有 index，也没有 fallback，缺失即 404。 */
    Files,

    /** 静态站点：根路径回 index；`spa` 打开时其余缺失路径也回 index。 */
    Web,
}
