package moe.lolosia.keel.ksp.ui

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.FunctionKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.validate

private const val UI_API = "moe.lolosia.keel.ui.UiApi"

/**
 * `@UiApi` 代码生成器。
 *
 * 对每个 `@UiApi` 接口生成：
 * - `<Api>UiProxy`：实现同一接口，把 suspend 方法转成 [KeelUiClient] 调用；
 * - `<Api>UiDispatcher`：实现 `UiApiHandler`，把线协议方法名派发回实现类。
 *
 * 当前约束（v1）：接口方法必须是 `suspend`，无参数或单参数，参数/返回值为 Unit、
 * 基础类型或 `@Serializable` 类；不支持 nullable / 泛型 / 集合 / Flow。
 */
class KeelUiProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        KeelUiProcessor(environment.codeGenerator, environment.logger)
}

private class KeelUiProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
) : SymbolProcessor {

    private var generated = false

    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (generated) return emptyList()
        val symbols = resolver.getSymbolsWithAnnotation(UI_API).toList()
        if (symbols.isEmpty()) return emptyList()
        val deferred = symbols.filterNot { it.validate() }
        if (deferred.isNotEmpty()) return deferred

        symbols.filterIsInstance<KSClassDeclaration>().forEach { declaration ->
            generate(declaration)
        }
        generated = true
        return emptyList()
    }

    private fun generate(declaration: KSClassDeclaration) {
        if (declaration.classKind != ClassKind.INTERFACE) {
            logger.error("@UiApi 只能标注在 interface 上", declaration)
            return
        }
        val simpleName = declaration.simpleName.asString()
        // `TemplateUiApi` → `TemplateUiProxy` / `TemplateUiDispatcher`，避免 UiApiUiProxy 这类重复后缀。
        val baseName = simpleName.removeSuffix("UiApi").ifEmpty { simpleName }
        val packageName = declaration.packageName.asString()
        val qualified = declaration.qualifiedName?.asString() ?: run {
            logger.error("@UiApi 接口必须有全限定名", declaration)
            return
        }
        val apiId = declaration.annotations
            .firstOrNull { it.shortName.asString() == "UiApi" }
            ?.arguments
            ?.firstOrNull { it.name?.asString() == "id" }
            ?.value as? String
            ?: ""
        val resolvedApiId = apiId.ifBlank { simpleName.lowercase() }

        val methods = declaration.declarations
            .filterIsInstance<KSFunctionDeclaration>()
            .filter { it.functionKind == FunctionKind.MEMBER }
            .filter { it.simpleName.asString() != "<init>" }
            .toList()
        if (methods.isEmpty()) {
            logger.warn("@UiApi 接口 $qualified 没有可用方法", declaration)
        }
        val methodModels = methods.mapNotNull { method -> buildMethod(declaration, method, resolvedApiId) }

        val dependencies = declaration.containingFile?.let { Dependencies(false, it) } ?: Dependencies(false)
        val file = codeGenerator.createNewFile(
            dependencies = dependencies,
            packageName = packageName,
            fileName = "${baseName}UiRpc",
            extensionName = "kt",
        )
        file.bufferedWriter().use { writer ->
            writer.write(render(packageName, baseName, qualified, resolvedApiId, methodModels))
        }
    }

    private fun buildMethod(
        owner: KSClassDeclaration,
        function: KSFunctionDeclaration,
        apiId: String,
    ): MethodModel? {
        val name = function.simpleName.asString()
        if (Modifier.SUSPEND !in function.modifiers) {
            logger.error("@UiApi.$apiId.$name 必须是 suspend 函数", function)
            return null
        }
        if (function.extensionReceiver != null) {
            logger.error("@UiApi.$apiId.$name 不支持扩展接收者", function)
            return null
        }
        if (function.typeParameters.isNotEmpty()) {
            logger.error("@UiApi.$apiId.$name 不支持泛型方法", function)
            return null
        }
        if (function.parameters.size > 1) {
            logger.error("@UiApi.$apiId.$name 目前只支持 0 或 1 个参数", function)
            return null
        }
        val parameter = function.parameters.firstOrNull()?.let { parameter ->
            val type = parameter.type.resolve()
            val wireType = wireTypeOf(type, function, "参数 ${parameter.name?.asString()}") ?: return null
            ParamModel(parameter.name?.asString() ?: "arg", wireType)
        }
        val returnTypeRef = function.returnType ?: run {
            logger.error("@UiApi.$apiId.$name 缺少返回类型", function)
            return null
        }
        if (parameter?.type?.isUnit == true) {
            logger.error("@UiApi.$apiId.$name 的参数不能是 Unit", function)
            return null
        }
        val returnType = wireTypeOf(returnTypeRef.resolve(), function, "返回值") ?: return null
        return MethodModel(name, parameter, returnType)
    }

    private fun wireTypeOf(type: KSType, function: KSFunctionDeclaration, label: String): WireType? {
        if (type.isMarkedNullable) {
            logger.error("@UiApi ${function.simpleName.asString()} 的$label 不支持 nullable", function)
            return null
        }
        if (type.arguments.isNotEmpty()) {
            logger.error("@UiApi ${function.simpleName.asString()} 的$label 不支持泛型参数", function)
            return null
        }
        val declaration = type.declaration
        val fqn = declaration.qualifiedName?.asString() ?: run {
            logger.error("@UiApi ${function.simpleName.asString()} 的$label 无法解析类型", function)
            return null
        }
        return when (fqn) {
            "kotlin.Unit" -> WireType(fqn, renderType = "Unit", serializer = null, isUnit = true)
            "kotlin.String", "kotlin.Boolean", "kotlin.Int", "kotlin.Long", "kotlin.Float", "kotlin.Double" ->
                WireType(fqn, renderType = fqn.removePrefix("kotlin."), serializer = "${fqn.removePrefix("kotlin.")}.serializer()")
            else -> WireType(fqn, renderType = fqn, serializer = "$fqn.serializer()")
        }
    }

    private fun render(
        packageName: String,
        baseName: String,
        qualified: String,
        apiId: String,
        methods: List<MethodModel>,
    ): String = buildString {
        appendLine("// 由 keel-ui-ksp 自动生成，请勿手工修改。")
        appendLine("package $packageName")
        appendLine()
        appendLine("import moe.lolosia.keel.ui.KeelUiClient")
        appendLine("import moe.lolosia.keel.ui.UiApiHandler")
        appendLine("import moe.lolosia.keel.ui.UiUnknownMethodException")
        appendLine("import moe.lolosia.keel.ui.UiWire")
        appendLine("import kotlinx.serialization.builtins.serializer")
        appendLine()

        // 页面侧代理
        appendLine("class ${baseName}UiProxy(private val client: KeelUiClient) : $qualified {")
        methods.forEach { method ->
            val params = method.param?.let { "${it.name}: ${it.type.renderType}" }.orEmpty()
            val returnType = if (method.result.isUnit) "Unit" else method.result.renderType
            appendLine("    override suspend fun ${method.name}($params): $returnType {")
            val argsExpr = method.param?.let { param ->
                "UiWire.encodeArgs(${param.type.serializer}, ${param.name})"
            } ?: "ByteArray(0)"
            if (method.result.isUnit) {
                appendLine("        client.callUnit(apiId = \"$apiId\", method = \"${method.name}\", args = $argsExpr)")
            } else {
                appendLine("        return client.call(")
                appendLine("            apiId = \"$apiId\",")
                appendLine("            method = \"${method.name}\",")
                appendLine("            args = $argsExpr,")
                appendLine("            resultSerializer = ${method.result.serializer},")
                appendLine("        )")
            }
            appendLine("    }")
            appendLine()
        }
        appendLine("}")
        appendLine()

        // 插件侧分发器
        appendLine("class ${baseName}UiDispatcher(private val impl: $qualified) : UiApiHandler {")
        appendLine("    override val apiId: String = \"$apiId\"")
        appendLine()
        appendLine("    override suspend fun dispatch(method: String, args: ByteArray): ByteArray = when (method) {")
        methods.forEach { method ->
            appendLine("        \"${method.name}\" -> {")
            val callArgs = method.param?.let { param ->
                appendLine("            val arg = UiWire.decodeArgs(${param.type.serializer}, args)")
                "arg"
            }.orEmpty()
            if (method.result.isUnit) {
                appendLine("            impl.${method.name}($callArgs)")
                appendLine("            ByteArray(0)")
            } else {
                appendLine("            val result = impl.${method.name}($callArgs)")
                appendLine("            UiWire.encode(${method.result.serializer}, result)")
            }
            appendLine("        }")
        }
        appendLine("        else -> throw UiUnknownMethodException(apiId, method)")
        appendLine("    }")
        appendLine("}")
    }

    private data class ParamModel(val name: String, val type: WireType)
    private data class MethodModel(val name: String, val param: ParamModel?, val result: WireType)
    private data class WireType(
        val fqn: String,
        val renderType: String,
        val serializer: String?,
        val isUnit: Boolean = false,
    )
}
