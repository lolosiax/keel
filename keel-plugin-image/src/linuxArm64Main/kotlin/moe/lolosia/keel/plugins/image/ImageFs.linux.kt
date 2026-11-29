package moe.lolosia.keel.plugins.image

import platform.posix.mkdir

internal actual fun makeDirectory(path: String): Boolean = mkdir(path, 0x1FFu) == 0
