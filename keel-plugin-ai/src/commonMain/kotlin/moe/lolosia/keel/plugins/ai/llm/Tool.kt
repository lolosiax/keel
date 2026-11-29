package moe.lolosia.keel.plugins.ai.llm

/**
 * 把 `object` 里的一个方法标注为可被模型调用的工具。
 *
 * `keel-ai-ksp` 据此生成 `ChatTool` 包装（各目标生成 `generatedTools()`）：
 * 方法名即工具名（可用 [name] 覆盖），参数按类型推导 JSON Schema。
 *
 * 方法可以是 `suspend` 的——生成的包装在协程里直接调用它。
 *
 * @param name 工具名；留空取方法名
 * @param description 工具描述；留空取方法 KDoc 首行
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
annotation class Tool(val name: String = "", val description: String = "")

/**
 * 描述 [Tool] 方法的参数。
 *
 * @param description 参数描述，进 JSON Schema
 * @param required 是否必填（默认是）；非必填时缺失用零值兜底，可空类型则传 `null`
 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.BINARY)
annotation class ToolParam(val description: String = "", val required: Boolean = true)
