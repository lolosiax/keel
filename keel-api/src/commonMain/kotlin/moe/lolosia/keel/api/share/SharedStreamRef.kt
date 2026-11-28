package moe.lolosia.keel.api.share

import kotlinx.serialization.Serializable

/**
 * 一条跨运行时流的引用。
 *
 * 流由共享对象的方法产生：`handle` 是产生它的对象句柄，Host 用它找到 owner；
 * `stream` 是 owner 运行时内的会话号，只在同一 owner 内有意义。
 *
 * 值本身可以安全地随方法返回值 / 参数传递；真正的内容按块拉取，不经过 CBOR。
 */
@Serializable
data class SharedStreamRef(val handle: Long, val stream: Long)
