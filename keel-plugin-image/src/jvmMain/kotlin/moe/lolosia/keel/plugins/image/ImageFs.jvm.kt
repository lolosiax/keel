package moe.lolosia.keel.plugins.image

import java.io.RandomAccessFile
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import kotlin.streams.toList

/**
 * JVM 调试回路的文件工具实现：`java.nio.file`。
 *
 * 路径拼接沿用 `/`，Windows 上 NIO 同样接受。
 */
internal actual object ImageFs {

    actual fun exists(path: String): Boolean = Files.exists(Paths.get(path))

    actual fun readBytes(path: String): ByteArray? = runCatching {
        Files.readAllBytes(Paths.get(path))
    }.getOrNull()

    actual fun writeBytes(path: String, bytes: ByteArray) {
        Files.write(Paths.get(path), bytes)
    }

    /** 追加写入；用于流式 ingest 边收边落盘。 */
    actual fun appendBytes(path: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        Files.write(
            Paths.get(path),
            bytes,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND,
        )
    }

    actual fun move(from: String, to: String): Boolean = runCatching {
        val target = Paths.get(to)
        Files.deleteIfExists(target)
        Files.move(Paths.get(from), target)
        true
    }.getOrDefault(false)

    /** 先写临时文件再替换，避免读到半个文件。 */
    actual fun writeAtomic(path: String, bytes: ByteArray) {
        val tmp = Paths.get("$path.tmp")
        runCatching {
            Files.write(tmp, bytes)
            Files.move(tmp, Paths.get(path), StandardCopyOption.REPLACE_EXISTING)
        }.onFailure {
            // 临时文件写不了（例如上层目录缺失）：退回直接写，语义与 Native 一致
            writeBytes(path, bytes)
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    actual fun delete(path: String): Boolean = runCatching {
        Files.deleteIfExists(Paths.get(path))
    }.getOrDefault(false)

    actual fun deleteTree(path: String) {
        val root = Paths.get(path)
        if (!Files.exists(root)) return
        if (Files.isDirectory(root)) {
            listNames(path).orEmpty().forEach { deleteTree("$path/$it") }
        }
        runCatching { Files.deleteIfExists(root) }
    }

    actual fun fileSize(path: String): Long = runCatching {
        Files.size(Paths.get(path))
    }.getOrDefault(0L)

    /** 把访问时间 / 修改时间刷新到现在；缩略图 LRU 用它记录命中。 */
    actual fun touch(path: String): Boolean = runCatching {
        Files.setLastModifiedTime(Paths.get(path), FileTime.fromMillis(System.currentTimeMillis()))
        true
    }.getOrDefault(false)

    /** 读取 `[offset, offset + length)`；越界或文件不存在返回 null。 */
    actual fun readRange(path: String, offset: Long, length: Long): ByteArray? {
        if (offset < 0L || length < 0L || length > Int.MAX_VALUE.toLong()) return null
        if (length == 0L) return ByteArray(0)
        return runCatching {
            RandomAccessFile(path, "r").use { file ->
                if (offset > file.length()) return@use null
                file.seek(offset)
                val buffer = ByteArray(length.toInt())
                var read = 0
                while (read < buffer.size) {
                    val count = file.read(buffer, read, buffer.size - read)
                    if (count <= 0) break
                    read += count
                }
                if (read <= 0) null else if (read == buffer.size) buffer else buffer.copyOf(read)
            }
        }.getOrNull()
    }

    actual fun listNames(dir: String): List<String>? = runCatching {
        val path = Paths.get(dir)
        if (!Files.isDirectory(path)) return@runCatching null
        Files.list(path).use { stream ->
            stream.map { entry -> entry.fileName.toString() }.toList()
        }
    }.getOrNull()

    actual fun mkdirs(path: String) {
        if (path.isEmpty()) return
        runCatching { Files.createDirectories(Paths.get(path)) }
            .onFailure { if (it !is FileAlreadyExistsException) throw it }
    }

    /** 最后修改时间（毫秒）；文件不存在返回 0。 */
    actual fun modifiedMillis(path: String): Long = runCatching {
        Files.getLastModifiedTime(Paths.get(path)).toMillis()
    }.getOrDefault(0L)
}
