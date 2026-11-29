package moe.lolosia.keel.ksp.ai

import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.*
import com.google.devtools.ksp.validate

/** `keel-ai-ksp` 的 KSP 入口。 */
class KeelAiToolProcessorProvider : SymbolProcessorProvider {

    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        KeelAiToolProcessor(environment.codeGenerator, environment.logger)
}

/**
 * `@Tool` 方法的 KSP 处理器。
 *
 * 扫描插件里的 `@Tool` 方法，把 `object` 方法包装成 `ChatTool`，汇总到与
 * `@KeelPluginMain` 同包的 `actual fun generatedTools()`（expect 声明由插件手写）。
 *
 * 支持标量参数（String / Int / Long / Double / Float / Boolean / 枚举）与可空类型；
 * 复杂参数类型（集合、嵌套对象）会在编译期报错。
 */
private class KeelAiToolProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
) : SymbolProcessor {

    private var written = false

    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (written) return emptyList()

        val mains = resolver.getSymbolsWithAnnotation(PLUGIN_MAIN)
            .filterIsInstance<KSClassDeclaration>()
            .toList()
        if (mains.isEmpty()) return emptyList()
        val deferredMains = mains.filterNot { it.validate() }
        if (deferredMains.isNotEmpty()) return deferredMains

        val functions = resolver.getSymbolsWithAnnotation(TOOL)
            .filterIsInstance<KSFunctionDeclaration>()
            .toList()
        // 没有 @Tool 的插件不生成任何东西，避免给不依赖 AI 的运行库凭空加一个类型
        if (functions.isEmpty()) {
            written = true
            return emptyList()
        }
        val deferredFunctions = functions.filterNot { it.validate() }
        if (deferredFunctions.isNotEmpty()) return deferredFunctions

        val pkg = mains.first().packageName.asString()
        if (pkg.isBlank()) {
            logger.error("@KeelPluginMain 不能位于默认包", mains.first())
            return emptyList()
        }

        val models = functions.mapNotNull { buildModel(it) }
        val file = codeGenerator.createNewFile(
            // 汇总多个源文件：把所有文件作为依赖，新增 / 删除工具才会重跑
            dependencies = Dependencies(true, *resolver.getAllFiles().toList().toTypedArray()),
            packageName = pkg,
            fileName = "GeneratedTools",
            extensionName = "kt",
        )
        file.bufferedWriter().use { it.write(render(pkg, models)) }
        written = true
        logger.info("[ai] 已生成 ${models.size} 个 @Tool 工具 → generatedTools()")
        return emptyList()
    }

    private fun buildModel(function: KSFunctionDeclaration): ToolModel? {
        if (function.extensionReceiver != null) {
            logger.error("@Tool 方法不支持扩展接收者：${function.simpleName.asString()}", function)
            return null
        }
        val owner = function.parentDeclaration as? KSClassDeclaration
        if (owner == null || owner.classKind != ClassKind.OBJECT) {
            logger.error("@Tool 只能标在 object 的方法上：${function.simpleName.asString()}", function)
            return null
        }
        val ownerFqn = owner.qualifiedName?.asString()
        if (ownerFqn == null) {
            logger.error("@Tool 所在 object 没有全限定名：${function.simpleName.asString()}", function)
            return null
        }

        val annotation = function.annotations.firstOrNull { it.qualifiedName() == TOOL }
        val name = annotation?.stringArg("name")?.ifBlank { null } ?: function.simpleName.asString()
        val description = annotation?.stringArg("description")?.ifBlank { null }
            ?: function.docString?.firstMeaningfulLine().orEmpty()

        val params = function.parameters.mapNotNull { it.toModel() }.toList()
        if (params.size != function.parameters.size) return null

        val returnType = function.returnType?.resolve()
        val returnTypeFqn = returnType?.declaration?.qualifiedName?.asString()
        val returnsUnit = returnType == null || returnTypeFqn == "kotlin.Unit"

        return ToolModel(
            ownerFqn = ownerFqn,
            fnName = function.simpleName.asString(),
            name = name,
            description = description,
            params = params,
            returnsUnit = returnsUnit,
            returnsString = returnTypeFqn == "kotlin.String",
        )
    }

    private fun KSValueParameter.toModel(): ParamModel? {
        val paramName = name?.asString() ?: return null
        val type = type.resolve()
        val declaration = type.declaration
        val typeFqn = declaration.qualifiedName?.asString()
        val nullable = type.isMarkedNullable

        val scalar = Scalar.of(typeFqn, declaration)
        if (scalar == null) {
            logger.error(
                "@Tool 参数 `${paramName}` 的类型 `${typeFqn}` 不支持（仅支持 String/Int/Long/Double/Float/Boolean/枚举）",
                this,
            )
            return null
        }

        val annotation = annotations.firstOrNull { it.qualifiedName() == TOOL_PARAM }
        val description = annotation?.stringArg("description").orEmpty()
        val required = annotation?.booleanArg("required") ?: true
        val enumValues = if (scalar == Scalar.ENUM && declaration is KSClassDeclaration) {
            declaration.declarations
                .filterIsInstance<KSClassDeclaration>()
                .filter { it.classKind == ClassKind.ENUM_ENTRY }
                .map { it.simpleName.asString() }
                .toList()
        } else {
            emptyList()
        }

        return ParamModel(
            name = paramName,
            scalar = scalar,
            nullable = nullable,
            required = required,
            description = description,
            enumType = if (scalar == Scalar.ENUM) typeFqn else null,
            enumValues = enumValues,
        )
    }

    private fun render(pkg: String, models: List<ToolModel>): String = buildString {
        appendLine("// 由 keel-ai-ksp 生成，请勿手改。")
        appendLine("package $pkg")
        appendLine()
        appendLine("import kotlinx.serialization.json.*")
        appendLine("import moe.lolosia.keel.plugins.ai.llm.ChatTool")
        appendLine()
        appendLine("internal actual fun generatedTools(): List<ChatTool> = listOf(")
        models.forEach { appendModel(it) }
        appendLine(")")
    }

    private fun StringBuilder.appendModel(model: ToolModel) {
        appendLine("        object : ChatTool {")
        appendLine("            override val name: String = ${model.name.quoted()}")
        appendLine("            override val description: String = ${model.description.quoted()}")
        appendLine("            override val parameters: JsonObject = buildJsonObject {")
        appendLine("                put(\"type\", \"object\")")
        appendLine("                putJsonObject(\"properties\") {")
        model.params.forEach { param ->
            appendLine("                    putJsonObject(${param.name.quoted()}) {")
            appendLine("                        put(\"type\", ${param.scalar.schemaType.quoted()})")
            if (param.description.isNotBlank()) {
                appendLine("                        put(\"description\", ${param.description.quoted()})")
            }
            if (param.enumValues.isNotEmpty()) {
                appendLine("                        putJsonArray(\"enum\") {")
                param.enumValues.forEach {
                    appendLine("                            add(${it.quoted()})")
                }
                appendLine("                        }")
            }
            appendLine("                    }")
        }
        appendLine("                }")
        val required = model.params.filter { it.required && !it.nullable }
        if (required.isNotEmpty()) {
            appendLine("                putJsonArray(\"required\") {")
            required.forEach { appendLine("                    add(${it.name.quoted()})") }
            appendLine("                }")
        }
        appendLine("            }")
        appendLine("            override suspend fun call(arguments: JsonObject): String {")
        model.params.forEachIndexed { index, param ->
            appendLine("                val arg$index = ${param.conversion}")
        }
        val args = model.params.indices.joinToString(", ") { "arg$it" }
        val invocation = "${model.ownerFqn}.${model.fnName}($args)"
        when {
            model.returnsUnit -> {
                appendLine("                $invocation")
                appendLine("                return \"ok\"")
            }

            model.returnsString -> appendLine("                return $invocation")
            else -> appendLine("                return $invocation.toString()")
        }
        appendLine("            }")
        appendLine("        },")
    }

    /** `@Tool` 方法：对象全限定名 + 方法名 + 工具元信息 + 参数。 */
    private data class ToolModel(
        val ownerFqn: String,
        val fnName: String,
        val name: String,
        val description: String,
        val params: List<ParamModel>,
        val returnsUnit: Boolean,
        val returnsString: Boolean,
    )

    /** 单个参数：名字、标量类别、可空性、必填性、描述与取值表达式。 */
    private data class ParamModel(
        val name: String,
        val scalar: Scalar,
        val nullable: Boolean,
        val required: Boolean,
        val description: String,
        val enumType: String?,
        val enumValues: List<String>,
    ) {

        /** 从 `arguments` 取出该参数并转成目标类型的 Kotlin 表达式。 */
        val conversion: String
            get() {
                val key = name.quoted()
                val accessor = "arguments[$key]?.jsonPrimitive"
                return when (scalar) {
                    Scalar.STRING -> read("$accessor?.contentOrNull", "\"\"")
                    Scalar.INT -> read("$accessor?.intOrNull", "0")
                    Scalar.LONG -> read("$accessor?.longOrNull", "0L")
                    Scalar.DOUBLE -> read("$accessor?.doubleOrNull", "0.0")
                    Scalar.FLOAT -> read("$accessor?.floatOrNull", "0f")
                    Scalar.BOOLEAN -> read("$accessor?.booleanOrNull", "false")
                    Scalar.ENUM -> enumConversion(key)
                }
            }

        private fun read(base: String, zero: String): String = when {
            nullable -> base
            required -> "$base ?: error(\"缺少必填参数 $name\")"
            else -> "$base ?: $zero"
        }

        private fun enumConversion(key: String): String {
            val type = enumType ?: error("枚举参数缺少类型：$name")
            val base = "arguments[$key]?.jsonPrimitive?.contentOrNull?.let { $type.valueOf(it) }"
            return when {
                nullable -> base
                required -> "$base ?: error(\"缺少必填参数 $name\")"
                else -> "$base ?: enumValues<$type>().first()"
            }
        }
    }

    /** 支持的标量类别。 */
    private enum class Scalar(val schemaType: String) {
        STRING("string"),
        INT("integer"),
        LONG("integer"),
        DOUBLE("number"),
        FLOAT("number"),
        BOOLEAN("boolean"),
        ENUM("string"),
        ;

        companion object {
            fun of(typeFqn: String?, declaration: KSDeclaration): Scalar? =
                when (typeFqn) {
                    "kotlin.String" -> STRING
                    "kotlin.Int" -> INT
                    "kotlin.Long" -> LONG
                    "kotlin.Double" -> DOUBLE
                    "kotlin.Float" -> FLOAT
                    "kotlin.Boolean" -> BOOLEAN
                    else -> if (declaration is KSClassDeclaration &&
                        declaration.classKind == ClassKind.ENUM_CLASS
                    ) ENUM else null
                }
        }
    }
}

/** 取有内容的注解参数。 */
private fun KSAnnotation.stringArg(name: String): String? =
    arguments.firstOrNull { it.name?.asString() == name }?.value as? String

/** 取布尔注解参数。 */
private fun KSAnnotation.booleanArg(name: String): Boolean? =
    arguments.firstOrNull { it.name?.asString() == name }?.value as? Boolean

private fun KSAnnotation.qualifiedName(): String? =
    annotationType.resolve().declaration.qualifiedName?.asString()

/** 取 KDoc 的第一行有内容文本（去掉前导 `*`）。 */
private fun String.firstMeaningfulLine(): String =
    lineSequence()
        .map { it.trim().removePrefix("*").trim() }
        .firstOrNull { it.isNotBlank() }
        .orEmpty()

/** 转成 Kotlin 字符串字面量（转义反斜杠、引号、换行与 `$`）。 */
private fun String.quoted(): String = buildString {
    append('"')
    for (c in this@quoted) {
        when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '$' -> append("\\$")
            else -> append(c)
        }
    }
    append('"')
}

private const val TOOL = "moe.lolosia.keel.plugins.ai.llm.Tool"
private const val TOOL_PARAM = "moe.lolosia.keel.plugins.ai.llm.ToolParam"
private const val PLUGIN_MAIN = "moe.lolosia.keel.api.annotation.KeelPluginMain"
