package moe.lolosia.keel.host.plugin

import java.io.File

internal actual fun mkdirs(path: String) {
    File(path).mkdirs()
}

internal actual fun listNames(dir: String): List<String>? {
    val file = File(dir)
    if (!file.isDirectory) return null
    return file.list()?.toList()
}

internal actual fun removeDirectory(path: String): Boolean {
    val file = File(path)
    if (!file.isDirectory) return false
    return file.delete()
}

internal actual fun nativePath(path: String): String =
    path.replace('/', File.separatorChar)

internal actual fun userDataRoot(appId: String): String? {
    val home = System.getenv("APPDATA") ?: System.getProperty("user.home") ?: return null
    return File(home, appId).absolutePath
}

internal actual fun userCacheRoot(appId: String): String? {
    val home = System.getenv("LOCALAPPDATA")
        ?: System.getenv("XDG_CACHE_HOME")
        ?: System.getProperty("user.home")
        ?: return null
    return File(home, appId).absolutePath
}
