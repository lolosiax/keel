package moe.lolosia.keel.api.worker

import moe.lolosia.keel.api.host.HostLink

/**
 * [HostLink] 的插件侧实现。
 *
 * - 通知直接投递（at-most-once）；
 * - 请求在 Worker 线程上重入事件泵同步等待，在其它线程上经 [WorkerBroker] 异步配对后阻塞等待。
 *
 * 因此 `ctx.classpath` / `ctx.storage` / `ctx.server.config` 等反向请求可以从任意插件线程调用。
 */
internal object HostLinkImpl : HostLink {

    override fun post(subject: Long, payload: ByteArray) {
        postToHost(subject.toULong(), payload)
    }

    override fun request(subject: Long, payload: ByteArray): ByteArray =
        callHost(subject.toULong(), payload)

    override suspend fun requestAsync(subject: Long, payload: ByteArray): ByteArray =
        callHostAsync(subject.toULong(), payload)
}
