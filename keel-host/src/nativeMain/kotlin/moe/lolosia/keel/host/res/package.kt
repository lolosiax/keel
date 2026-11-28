package moe.lolosia.keel.host.res

/** 资源解析 / 拉取的单次等待上限。 */
internal const val RESOLVE_TIMEOUT_MS = 10_000L
internal const val PULL_TIMEOUT_MS = 30_000L
internal const val CLOSE_TIMEOUT_MS = 1_000L

/** 文件流单块大小。 */
internal const val FILE_CHUNK = 64 * 1024

/**
 * 归一化相对根路径；返回 `null` 表示含 `..`、空段或盘符。
 *
 * 空字符串是合法的，表示资源根本身。
 */
internal fun normalizeResourceRoot(value: String): String? {
    val clean = value.trim().replace('\\', '/').trim('/')
    if (clean.isEmpty()) return ""
    val segments = clean.split('/')
    if (segments.any { it.isEmpty() || it == "." || it == ".." || it.contains(':') }) {
        return null
    }
    return segments.joinToString("/")
}

/** 绝对路径：POSIX `/...`、Windows 盘符或 UNC。 */
internal fun isAbsolutePath(value: String): Boolean {
    val clean = value.replace('\\', '/')
    return clean.startsWith("/") ||
        (clean.length >= 2 && clean[1] == ':' && clean[0].isLetter())
}

/** 把根与逻辑名拼成相对路径；根为空时直接用逻辑名。 */
internal fun joinResourcePath(root: String, name: String): String =
    if (root.isEmpty()) name else "$root/$name"
