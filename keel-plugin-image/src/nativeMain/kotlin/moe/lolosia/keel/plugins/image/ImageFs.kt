package moe.lolosia.keel.plugins.image

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.FILE
import platform.posix.closedir
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.remove
import platform.posix.rename
import platform.posix.rmdir
import platform.posix.utime

/**
 * Native 侧的文件工具实现：POSIX `FILE*` / `dirent`，不碰 Host 的工作目录。
 */
@OptIn(ExperimentalForeignApi::class)
internal actual object ImageFs {

    actual fun exists(path: String): Boolean {
        val file = fopen(path, "rb")
        if (file != null) {
            fclose(file)
            return true
        }
        // 目录在 Windows 上打不开文件句柄，用 opendir 再确认一次
        val directory = opendir(path) ?: return false
        closedir(directory)
        return true
    }

    actual fun readBytes(path: String): ByteArray? {
        val file = fopen(path, "rb") ?: return null
        try {
            val chunks = mutableListOf<ByteArray>()
            var total = 0
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = buffer.usePinned { pinned ->
                    fread(pinned.addressOf(0), 1uL, buffer.size.toULong(), file).toInt()
                }
                if (read <= 0) break
                chunks += buffer.copyOf(read)
                total += read
            }
            val result = ByteArray(total)
            var offset = 0
            for (chunk in chunks) {
                chunk.copyInto(result, offset)
                offset += chunk.size
            }
            return result
        } finally {
            fclose(file)
        }
    }

    actual fun writeBytes(path: String, bytes: ByteArray) {
        val file = fopen(path, "wb") ?: throw IllegalStateException("cannot write $path")
        try {
            writeFully(file, bytes, path)
        } finally {
            fclose(file)
        }
    }

    /** 追加写入；用于流式 ingest 边收边落盘。 */
    actual fun appendBytes(path: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val file = fopen(path, "ab") ?: throw IllegalStateException("cannot write $path")
        try {
            writeFully(file, bytes, path)
        } finally {
            fclose(file)
        }
    }

    private fun writeFully(file: CPointer<FILE>?, bytes: ByteArray, path: String) {
        if (bytes.isEmpty()) return
        val written = bytes.usePinned { pinned ->
            fwrite(pinned.addressOf(0), 1uL, bytes.size.toULong(), file)
        }
        check(written.toInt() == bytes.size) { "short write: $path" }
    }

    actual fun move(from: String, to: String): Boolean {
        remove(to)
        return rename(from, to) == 0
    }

    /** 先写临时文件再替换，避免读到半个文件。 */
    actual fun writeAtomic(path: String, bytes: ByteArray) {
        val tmp = "$path.tmp"
        writeBytes(tmp, bytes)
        remove(path)
        if (rename(tmp, path) != 0) {
            writeBytes(path, bytes)
            remove(tmp)
        }
    }

    actual fun delete(path: String): Boolean = remove(path) == 0

    actual fun deleteTree(path: String) {
        if (!exists(path)) return
        listNames(path).orEmpty().forEach { deleteTree("$path/$it") }
        rmdir(path)
    }

    actual fun fileSize(path: String): Long {
        val file = fopen(path, "rb") ?: return 0L
        try {
            if (!seekEnd(file)) return 0L
            return tell(file).coerceAtLeast(0L)
        } finally {
            fclose(file)
        }
    }

    /** 把访问时间 / 修改时间刷新到现在；缩略图 LRU 用它记录命中。 */
    actual fun touch(path: String): Boolean = utime(path, null) == 0

    /** 最后修改时间（毫秒）；文件不存在返回 0。 */
    actual fun modifiedMillis(path: String): Long = fileModifiedMillis(path)

    /** 读取 `[offset, offset + length)`；越界或文件不存在返回 null。 */
    actual fun readRange(path: String, offset: Long, length: Long): ByteArray? {
        if (offset < 0L || length < 0L || length > Int.MAX_VALUE.toLong()) return null
        val file = fopen(path, "rb") ?: return null
        try {
            if (!seekStart(file, offset)) return null
            val buffer = ByteArray(length.toInt())
            if (buffer.isEmpty()) return buffer
            val read = buffer.usePinned { pinned ->
                fread(pinned.addressOf(0), 1uL, buffer.size.toULong(), file).toInt()
            }
            if (read <= 0) return null
            return if (read == buffer.size) buffer else buffer.copyOf(read)
        } finally {
            fclose(file)
        }
    }

    actual fun listNames(dir: String): List<String>? {
        val handle = opendir(dir) ?: return null
        val result = mutableListOf<String>()
        try {
            while (true) {
                val entry = readdir(handle) ?: break
                val name = entry.pointed.d_name.toKString()
                if (name == "." || name == "..") continue
                result += name
            }
        } finally {
            closedir(handle)
        }
        return result
    }

    actual fun mkdirs(path: String) {
        if (path.isEmpty()) return
        val parent = path.substringBeforeLast('/', "")
        if (parent.isNotEmpty()) mkdirs(parent)
        makeDirectory(path)
    }
}

/** `mkdir` 在 mingw 与 linux 的参数不同，按目标实现。 */
internal expect fun makeDirectory(path: String): Boolean

/** 最后修改时间（毫秒）；文件不存在返回 0。字段名在 mingw / glibc 上不同。 */
internal expect fun fileModifiedMillis(path: String): Long

/** `fseek` / `ftell` 的 `long` 宽度在 mingw（32 位）与 linux（64 位）不同。 */
@OptIn(ExperimentalForeignApi::class)
internal expect fun seekStart(file: CPointer<FILE>?, offset: Long): Boolean

@OptIn(ExperimentalForeignApi::class)
internal expect fun seekEnd(file: CPointer<FILE>?): Boolean

@OptIn(ExperimentalForeignApi::class)
internal expect fun tell(file: CPointer<FILE>?): Long
