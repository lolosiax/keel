package moe.lolosia.keel.host.res

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.FILE
import platform.posix.SEEK_SET
import platform.posix.fseeko
import platform.posix.stat as statStruct

@OptIn(ExperimentalForeignApi::class)
internal actual fun fileLastModifiedOrNull(path: String): Long? = memScoped {
    val info = alloc<statStruct>()
    if (platform.posix.stat(path, info.ptr) != 0) return@memScoped null
    info.st_mtim.tv_sec * 1000L
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun seekFile(file: CPointer<FILE>, offset: Long): Boolean =
    fseeko(file, offset, SEEK_SET) == 0
