package moe.lolosia.keel.abi.jvm

/**
 * JVM 调试回路的线协议常量。
 *
 * 数值与 `keel-abi/src/nativeCpp/keel_abi.h` 保持一致；Host 与插件都从这里取，
 * 避免两边各写一份魔法数字。业务 subject 仍使用 `moe.lolosia.keel.api.host.HostSubjects`
 * （0x1000 起），不重复定义。
 */
object KeelProtocol {

    // —— KeelEventKind ——
    const val EVENT_COMMAND: Int = 1
    const val EVENT_COMPLETE: Int = 2
    const val EVENT_CANCEL: Int = 3
    const val EVENT_BUS: Int = 4
    const val EVENT_DISPOSE: Int = 5
    const val EVENT_SHUTDOWN: Int = 6
    const val EVENT_LOG: Int = 7

    // —— KeelStatus ——
    const val STATUS_OK: Int = 0
    const val STATUS_INVALID: Int = 1
    const val STATUS_FULL: Int = 2
    const val STATUS_TIMEOUT: Int = 3
    const val STATUS_CLOSED: Int = 4
    const val STATUS_UNSUPPORTED: Int = 5
    const val STATUS_FAILED: Int = 6

    // —— 协议 subject（< 0x1000） ——
    const val SUBJECT_START: Long = 1
    const val SUBJECT_PING: Long = 2
    const val SUBJECT_TIMER: Long = 3
    const val SUBJECT_ROUTE_REGISTER: Long = 4
    const val SUBJECT_HTTP: Long = 5
    const val SUBJECT_WAKE: Long = 6
    const val SUBJECT_CONSOLE: Long = 7
    const val SUBJECT_SERVICE_REGISTER: Long = 8
    const val SUBJECT_SERVICE_CALL: Long = 9
    const val SUBJECT_LOG_WAKE: Long = 10
    const val SUBJECT_MESSAGE: Long = 11
    const val SUBJECT_HTTP_STREAM_PULL: Long = 12
    const val SUBJECT_HTTP_STREAM_CLOSE: Long = 13
    const val SUBJECT_RESOURCE_RESOLVE: Long = 14
    const val SUBJECT_RESOURCE_PULL: Long = 15
    const val SUBJECT_RESOURCE_CLOSE: Long = 16
    const val SUBJECT_AUTHN: Long = 0x800
    const val SUBJECT_AUTHZ: Long = 0x801
}
