package moe.lolosia.keel.plugins.image

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.FILE
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.mkdir
import platform.posix.stat

internal actual fun makeDirectory(path: String): Boolean = mkdir(path, 0x1FFu) == 0

@OptIn(ExperimentalForeignApi::class)
internal actual fun fileModifiedMillis(path: String): Long = memScoped {
    val info = alloc<stat>()
    if (stat(path, info.ptr) != 0) 0L else info.st_mtim.tv_sec * 1000L
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun seekStart(file: CPointer<FILE>?, offset: Long): Boolean =
    fseek(file, offset, SEEK_SET) == 0

@OptIn(ExperimentalForeignApi::class)
internal actual fun seekEnd(file: CPointer<FILE>?): Boolean = fseek(file, 0L, SEEK_END) == 0

@OptIn(ExperimentalForeignApi::class)
internal actual fun tell(file: CPointer<FILE>?): Long = ftell(file)
