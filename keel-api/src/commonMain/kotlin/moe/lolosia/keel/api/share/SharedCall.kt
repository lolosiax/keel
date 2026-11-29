package moe.lolosia.keel.api.share

import kotlinx.serialization.Serializable

/**
 * 一次共享对象方法调用的信封。
 *
 * @property typeId 调用点的静态类型；Host 用它选路由并校验对象是否导出该类型
 * @property handle 对象句柄
 * @property method 方法线名；`base.` 前缀表示只跑声明方的基类体
 * @property args 参数的 CBOR 字节
 * @property owner true 表示直接发给对象所有者（影子转发覆盖方法时使用）
 * @property overrides 实例方实际覆盖的方法线名；由 Host 在转发时填入
 * @property callId 本跳调用 id；调用方生成，用于心跳与 RST 定位（空表示不支持取消的旧调用）
 * @property rootCallId 整条调用链的根 id；嵌套调用继承上游的值
 * @property parentCallId 直接上游调用的 [callId]；用于沿调用树向下传播 RST
 */
@Serializable
data class SharedCall(
    val typeId: String,
    val handle: Long,
    val method: String,
    val args: ByteArray = ByteArray(0),
    val owner: Boolean = false,
    val overrides: List<String> = emptyList(),
    val callId: String = "",
    val rootCallId: String = "",
    val parentCallId: String = "",
)
