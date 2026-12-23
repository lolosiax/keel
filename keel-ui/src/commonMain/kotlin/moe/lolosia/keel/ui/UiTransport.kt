package moe.lolosia.keel.ui

/**
 * UI RPC 的底层字节传输。
 *
 * 请求与应答都是 `UiWire` 编码后的字节；传输层不解析业务方法，
 * 只负责把一帧送到插件并从插件拿回一帧应答。
 *
 * 页面侧实现：WebView2 `postMessage`；插件/测试侧实现：[LocalUiTransport] 或后续的
 * `keel-plugin-webview` 管道传输。
 */
interface UiTransport {

    /** 发送一帧请求并挂起等待一帧应答；取消时实现应尽量通知对端中止。 */
    suspend fun request(payload: ByteArray): ByteArray
}

/** 插件侧生成分发器需要实现的统一入口。 */
interface UiApiHandler {

    val apiId: String

    /**
     * 在插件协程中执行一次方法调用。
     *
     * @param method 方法线名（Kotlin 函数名）
     * @param args 参数编码（无参数为空数组）
     * @return 返回值编码（Unit 为空数组）
     */
    suspend fun dispatch(method: String, args: ByteArray): ByteArray
}
