package moe.lolosia.keel.api.res

/**
 * 插件实现这个接口，把逻辑路径映射成资源。
 *
 * [resolve] 收到的 `name` 已由 Host 归一化，并且已经确认不含 `..`、不越界；
 * 插件不需要也不应该再解析 HTTP 路径、Range 或条件请求头。
 */
fun interface ResourceResolver {

    /** 找不到资源时返回 `null`。 */
    suspend fun resolve(name: String): Resource?
}
