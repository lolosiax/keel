package moe.lolosia.keel.abi.jvm

/**
 * 插件运行时的入站句柄。
 *
 * `KeelHostBridge` 只覆盖「插件 → Host」；HTTP 请求、Host 发起的 SPI 询问等
 * 「Host → 插件」事件需要这个句柄。它由插件侧的 `JvmPluginWorker.enterJvm(...)`
 * 返回，Host 通过反射拿到后即可跨 ClassLoader 投递，无需共享任何 Kotlin 业务类型。
 *
 * 线程模型：
 * - [deliver] 可从任意 Host 线程调用，只做入队；
 * - [shutdown] 投递停止信号并唤醒 Worker；
 * - [awaitTermination] 由插件自己的 Worker 线程在初始化完成后调用，阻塞到停止。
 */
interface KeelPluginRuntime {

    /**
     * 投递一条入站事件。
     *
     * @param type [KeelProtocol.EVENT_COMMAND] 等事件类型
     * @param subject 协议 subject 或 `HostSubjects`
     * @param correlation 请求 / 应答配对；0 表示单向
     * @param status 仅 COMPLETE 使用
     * @param source 发送方模块 id；Host 为 0
     */
    fun deliver(
        type: Int,
        subject: Long,
        correlation: Long,
        status: Int,
        source: Long,
        payload: ByteArray,
    )

    /** 请求停止；幂等。 */
    fun shutdown()

    /** 阻塞直到 Worker 事件循环退出；只应在插件 Worker 线程调用。 */
    fun awaitTermination()
}
