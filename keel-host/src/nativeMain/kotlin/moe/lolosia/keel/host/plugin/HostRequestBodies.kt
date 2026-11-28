package moe.lolosia.keel.host.plugin

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import moe.lolosia.keel.abi.c.*
import moe.lolosia.keel.api.host.HttpBodyReply
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite
import platform.posix.remove
import kotlin.random.Random

/**
 * 请求体缓存：小请求体留内存，大请求体落 `<cacheRoot>/.http/`。
 *
 * 读取只在事件泵线程发生；创建 / 释放由 Ktor 线程在分发前后调用，
 * 两侧不会同时访问同一个请求体。
 */
internal object HostRequestBodies {

    /** 分块大小；越大往返次数越少，但要为每个在途请求预留同等内存。 */
    private const val CHUNK_BYTES = 1024 * 1024

    private var root: String = "."

    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建请求体互斥量失败")

    private val bodies = mutableMapOf<String, StoredRequestBody>()

    private inline fun <T> withLock(block: () -> T): T {
        keel_lock_acquire(lock)
        try {
            return block()
        } finally {
            keel_lock_release(lock)
        }
    }

    /** 初始化缓存根；目录不存在时创建。 */
    fun init(cacheRoot: String) {
        root = cacheRoot.trimEnd('/', '\\').ifEmpty { "." }
        mkdirs("$root/.http")
    }

    /** 内存请求体；不进入注册表，分块读取返回 EOF。 */
    fun memory(bytes: ByteArray): StoredRequestBody =
        StoredRequestBody(id = null, memory = bytes, path = null, length = bytes.size.toLong())

    /** 开启一个落盘写入器；调用方负责 [Spool.finish] 或 [Spool.abort]。 */
    fun openSpool(): Spool {
        val id = withLock { newId() }
        return Spool(id, spoolPath(id))
    }

    /** 按 [id] 读取下一块；[pluginId] 必须是请求的目标插件。 */
    fun read(pluginId: ULong, id: String): HttpBodyReply = withLock {
        val body = bodies[id] ?: throw IllegalArgumentException("请求体不存在或已释放：$id")
        body.read(pluginId, CHUNK_BYTES)
    }

    /** 释放请求体并删除落盘缓存；内存请求体是空操作。 */
    fun release(body: StoredRequestBody?) {
        val id = body?.id ?: return
        withLock {
            bodies.remove(id)
            body.close()
        }
    }

    private fun newId(): String =
        "b" + Random.nextLong().toULong().toString(16) +
            Random.nextLong().toULong().toString(16)

    private fun spoolPath(id: String): String = "$root/.http/$id.bin"

    private fun register(id: String, path: String, length: Long): StoredRequestBody =
        StoredRequestBody(id, null, path, length).also { withLock { bodies[id] = it } }

    /** 落盘写入器；写完调用 [finish]，异常路径调用 [abort]。 */
    @OptIn(ExperimentalForeignApi::class)
    class Spool internal constructor(
        private val id: String,
        private val path: String,
    ) {

        private val file = fopen(path, "wb")
            ?: throw IllegalStateException("无法创建请求体缓存：$path")

        private var length: Long = 0
        private var closed: Boolean = false

        /** 追加一块；[size] 是 [bytes] 中实际有效的字节数。 */
        fun append(bytes: ByteArray, size: Int) {
            if (size <= 0) return
            val written = bytes.usePinned {
                fwrite(it.addressOf(0), 1uL, size.toULong(), file)
            }
            check(written.toInt() == size) { "请求体缓存写入不完整：$path" }
            length += size
        }

        /** 关闭写入并登记到请求体表。 */
        fun finish(): StoredRequestBody {
            closeFile()
            return register(id, path, length)
        }

        /** 放弃本次写入并删除临时文件。 */
        fun abort() {
            closeFile()
            remove(path)
        }

        private fun closeFile() {
            if (closed) return
            closed = true
            fclose(file)
        }
    }
}
