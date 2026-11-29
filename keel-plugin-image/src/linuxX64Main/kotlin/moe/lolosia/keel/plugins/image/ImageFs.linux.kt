package moe.lolosia.keel.plugins.image

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.FILE
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.mkdir

internal actual fun makeDirectory(path: String): Boolean = mkdir(path, 0x1FFu) == 0

@OptIn(ExperimentalForeignApi::class)
internal actual fun seekStart(file: CPointer<FILE>?, offset: Long): Boolean =
    fseek(file, offset, SEEK_SET) == 0

@OptIn(ExperimentalForeignApi::class)
internal actual fun seekEnd(file: CPointer<FILE>?): Boolean = fseek(file, 0L, SEEK_END) == 0

@OptIn(ExperimentalForeignApi::class)
internal actual fun tell(file: CPointer<FILE>?): Long = ftell(file)
