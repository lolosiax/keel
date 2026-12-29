package moe.lolosia.template.ui.api

import kotlinx.serialization.Serializable
import moe.lolosia.keel.ui.UiApi

/** 模板页面的运行状态。 */
@Serializable
data class TemplateState(
    val title: String,
    val count: Int,
)

@Serializable
data class TemplateEchoRequest(
    val message: String,
)

@Serializable
data class TemplateEchoReply(
    val message: String,
    val length: Int,
)

/**
 * 模板页面的 UI API 契约。
 *
 * 这是唯一需要手写的接口；页面侧 `TemplateUiApiUiProxy` 与插件侧
 * `TemplateUiApiUiDispatcher` 均由 `keel-ui-ksp` 生成。
 */
@UiApi("template")
interface TemplateUiApi {

    /** 读取当前状态。 */
    suspend fun state(): TemplateState

    /** 回显一条文本；验证带参数的 DTO 往返。 */
    suspend fun echo(request: TemplateEchoRequest): TemplateEchoReply

    /** 返回固定问候语；验证基础类型返回。 */
    suspend fun ping(): String

    /** 重置计数；验证 Unit 返回。 */
    suspend fun reset()
}
