package moe.lolosia.keel.abi.jvm

/**
 * Host 提供给插件的字节通道。
 *
 * 这是 JVM 调试回路中 **唯一** 允许跨 ClassLoader 共享的契约：
 *
 * - 签名只能出现 JDK 类型、`ByteArray` 与基本类型；
 * - 不能出现 `PluginContext` / `Plugin` / `Throwable` 等 Kotlin 业务类型；
 * - 它必须由 Host 的 App ClassLoader 提供（parent-first），插件 fat jar 不得自带副本。
 *
 * 语义与 Native 的 C 事件队列一致：`post` 是单向通知，`request` 阻塞等待配对回包。
 * 插件侧由 `JvmHostLink` 适配成 `HostLink`；Host 侧由 `JvmHostBridgeImpl` 实现。
 */
interface KeelHostBridge {

    /** Host 分配给本插件的模块 id。 */
    val pluginId: Long

    /** 单向通知：at-most-once，不等待 Host 处理结果。 */
    fun post(type: Int, subject: Long, payload: ByteArray)

    /**
     * 请求 Host 并阻塞等待应答。
     *
     * 只能在插件 Worker 线程调用；等待期间由 Worker 继续分发其它事件。
     */
    fun request(subject: Long, payload: ByteArray): ByteArray

    /** 回一条成功应答；由插件在 Worker 之外异步回包时使用。 */
    fun respond(correlation: Long, payload: ByteArray)

    /** 回一条失败应答；`message` 会被插件 / Host 侧重建成远程异常。 */
    fun fail(correlation: Long, code: Int, message: String)
}
