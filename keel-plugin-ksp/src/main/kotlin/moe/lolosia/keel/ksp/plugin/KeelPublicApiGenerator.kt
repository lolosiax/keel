package moe.lolosia.keel.ksp.plugin

import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.*

/**
 * `@PublicApi` 代码生成器。
 *
 * 扫描本模块的 `@PublicApi` 类型，生成：
 * - `KeelPluginPublicApi`：类型声明、分发器收集、插件单例登记；
 * - 声明方侧的 `<Type>Dispatcher` / `<Type>Shadow`；
 * - 本地代理 `<Type>Proxy`。
 *
 * 标了 `@PublicApiHandler(Type::class)` 的类型视为「胶水手写」，不生成上述类，
 * 由开发者自行提供（例如通过 `constructor(...)` 注册的所有者侧分发器）。
 */
internal class KeelPublicApiGenerator(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
) {

    private enum class Kind { CLASS, INTERFACE, PLUGIN, VALUE }

    /** 本轮生成的代理是否需要 `PublicApiDirectory`；由 [apiDirectoryNeeds] 回填。 */
    private var directoryNeeds: Map<String, Boolean> = emptyMap()

    private sealed interface Wire {
        object Unit : Wire

        /** 按值传递的 `@Serializable` 类型；[type] 是源码里的 Kotlin 类型文本。 */
        data class Value(val type: String) : Wire

        /**
         * 跨运行时按句柄传递的对象。
         *
         * @property fqn 元素类型全名；列表时是元素类型
         * @property proxy 元素类型的本地代理类全名
         * @property nullable 可空单值；线格式里句柄 `0` 表示 null
         * @property list 共享对象列表；线格式是 `List<SharedRef>`
         */
        data class Shared(
            val fqn: String,
            val proxy: String,
            val nullable: Boolean = false,
            val list: Boolean = false,
        ) : Wire

        /**
         * 跨运行时的流；只能作为方法返回值。
         *
         * @property element 元素线格式
         * @property raw 元素是 `ByteArray`：按原始字节传输，不经过 CBOR
         */
        data class Flow(val element: Wire, val raw: Boolean) : Wire
    }

    private class Param(val name: String, val fqn: String, val wire: Wire)

    /** 标 `@LocalMember` 的可空 `var` 属性；代理在本地持有，不参与跨界分发。 */
    private class LocalProperty(val name: String, val type: String)

    private class Method(
        val name: String,
        val suspend: Boolean,
        val open: Boolean,
        val params: List<Param>,
        val result: Wire,
        val resultFqn: String,
    )

    private class TypeModel(
        val declaration: KSClassDeclaration,
        val fqn: String,
        val simpleName: String,
        val id: String,
        val kind: Kind,
        val manual: Boolean,
        val supported: Boolean,
        val methods: List<Method>,
        /** `@LocalMember` 属性；只由生成的代理在本地实现，不进入 dispatcher。 */
        val localProperties: List<LocalProperty> = emptyList(),
        /** 契约来自依赖（klib）而不是本模块源码：只生成提供者侧分发器，不生成镜像 / 代理。 */
        val external: Boolean = false,
    ) {
        val hasBase: Boolean get() = kind == Kind.CLASS
        val isValue: Boolean get() = kind == Kind.VALUE
        val packageName: String get() = fqn.substringBeforeLast('.')
        val annotatedSingleton: Boolean
            get() = kind == Kind.PLUGIN ||
                declaration.annotations.any {
                    it.annotationType.resolve().declaration.qualifiedName?.asString() == SINGLETON
                }

        /** 是否有 `@Singleton` 实现类提供本契约；由 [singletonProviders] 回填。 */
        var providedSingleton: Boolean = false

        val singleton: Boolean get() = annotatedSingleton || providedSingleton
        val dispatcherNeedsDirectory: Boolean
            get() = methods.any { method ->
                method.result is Wire.Shared || method.params.any { it.wire is Wire.Shared }
            }
        val proxyFqn: String get() = "$packageName.${simpleName}Proxy"
        val shadowFqn: String get() = "$packageName.${simpleName}Shadow"
        val dispatcherFqn: String get() = "$packageName.${simpleName}Dispatcher"
    }

    private class HandlerEntry(
        val target: String,
        val expression: String,
        val usesPlugin: Boolean,
    )

    private class Instantiation(val expression: String, val usesPlugin: Boolean)

    /** 一个 `@Inject` 属性的解析结果；[local] 决定走本地注册表还是 `PluginContext` 访问器。 */
    private class InjectProperty(
        val name: String,
        val typeFqn: String,
        val nullable: Boolean,
        val local: Boolean,
        val accessor: String,
        val accessorPackage: String,
    )

    /** 一个含 `@Inject` 属性的目标类。 */
    private class InjectTarget(
        val fqn: String,
        val properties: List<InjectProperty>,
    )

    private class SingletonProvider(
        val declaration: KSClassDeclaration,
        val implFqn: String,
        val simpleName: String,
        val contracts: List<TypeModel>,
        val useContext: Boolean,
        val usePlugin: Boolean,
    )

    /**
     * `@PublicApiProvider` 声明的实现：一个实例同时提供 [contracts] 里的全部契约。
     *
     * 句柄在运行期按实例登记，所有方法走同一个分发器，所以这里生成的是
     * 「多契约并集」的分发器，而不是每个契约一份。
     */
    private class UnionProvider(
        val declaration: KSClassDeclaration,
        val implFqn: String,
        val simpleName: String,
        val contracts: List<TypeModel>,
        val useContext: Boolean,
        val usePlugin: Boolean,
        val singleton: Boolean,
    )

    fun generate(
        resolver: Resolver,
        main: KSClassDeclaration,
        apiDir: String? = null,
        contractFirst: Boolean = false,
    ) {
        val mainFqn = main.qualifiedName?.asString()
        if (mainFqn == null) {
            logger.error("@KeelPluginMain 只能标在具名类上", main)
            return
        }

        val declared = resolver.getSymbolsWithAnnotation(PUBLIC_API)
            .filterIsInstance<KSClassDeclaration>()
            .filter {
                it.classKind == ClassKind.CLASS ||
                    it.classKind == ClassKind.INTERFACE ||
                    it.classKind == ClassKind.OBJECT ||
                    it.classKind == ClassKind.ENUM_CLASS
            }
            .toList()

        // @KeelPluginMain 语义上等价于 @PublicApi + @Singleton。
        // KSP 不会传播元注解，这里显式把插件本体并入声明集合。
        val declarations = (declared + main)
            .filter {
                it.classKind == ClassKind.CLASS ||
                    it.classKind == ClassKind.INTERFACE ||
                    it.classKind == ClassKind.OBJECT ||
                    it.classKind == ClassKind.ENUM_CLASS
            }
            .distinctBy { it.qualifiedName?.asString() }
            .sortedBy { it.qualifiedName?.asString() }
            .toList()

        val handlerDeclarations = resolver.getSymbolsWithAnnotation(PUBLIC_API_HANDLER)
            .filterIsInstance<KSClassDeclaration>()
            .distinctBy { it.qualifiedName?.asString() }
            .sortedBy { it.qualifiedName?.asString() }
            .toList()

        val manualTargets = handlerDeclarations.mapNotNull { handlerTarget(it) }.toSet()
        val handlerEntries = handlerDeclarations.mapNotNull { handler ->
            val target = handlerTarget(handler)
            if (target == null) {
                logger.error("@PublicApiHandler 的 type 无法解析", handler)
                return@mapNotNull null
            }
            val instantiation = handlerInstantiation(handler, mainFqn, main.asStarProjectedType())
            if (instantiation == null) {
                // 所有者侧手写分发器通常通过 constructor(...) 注册，不需要进 handlers
                logger.info("@PublicApiHandler ${handler.qualifiedName} 不在 setup 里实例化", handler)
                return@mapNotNull null
            }
            HandlerEntry(target, instantiation.expression, instantiation.usesPlugin)
        }

        // 句柄类型（共享对象）才参与 declare / 分发；DTO / 枚举走按值传递。
        val sharedNames: Map<String, String> = declarations
            .filter { !isValueDeclaration(it) }
            .mapNotNull { declaration ->
                declaration.qualifiedName?.asString()?.let { it to declaration.simpleName.asString() }
            }
            .toMap()

        val models = declarations.mapNotNull { declaration ->
            val fqn = declaration.qualifiedName?.asString() ?: return@mapNotNull null
            val kind = when {
                fqn == mainFqn -> Kind.PLUGIN
                isValueDeclaration(declaration) -> Kind.VALUE
                declaration.classKind == ClassKind.INTERFACE -> Kind.INTERFACE
                declaration.classKind == ClassKind.CLASS -> Kind.CLASS
                else -> {
                    logger.error("@PublicApi 暂不支持 object 类型：$fqn", declaration)
                    return@mapNotNull null
                }
            }
            val manual = fqn in manualTargets
            val methods = if (manual || kind == Kind.VALUE) emptyList() else
                extractMethods(declaration, kind, sharedNames)
            if (kind == Kind.VALUE &&
                declaration.classKind == ClassKind.CLASS &&
                !isSerializable(declaration)
            ) {
                logger.error(
                    "@PublicApi 值类型必须标 @Serializable，否则无法按值跨插件传递：$fqn",
                    declaration,
                )
            }
            TypeModel(
                declaration = declaration,
                fqn = fqn,
                simpleName = declaration.simpleName.asString(),
                id = idOf(declaration) ?: fqn,
                kind = kind,
                manual = manual,
                supported = manual || kind == Kind.VALUE || methods != null,
                methods = methods ?: emptyList(),
                localProperties = if (manual) emptyList() else localMembers(declaration, kind),
            )
        }

        models.forEach { model ->
            if (model.kind == Kind.PLUGIN || model.manual) return@forEach
            model.methods.forEach { method ->
                (method.params.map { it.wire } + method.result).forEach { wire ->
                    if (wire is Wire.Shared && wire.fqn !in sharedNames) {
                        logger.error("共享类型 ${wire.fqn} 未被声明为 @PublicApi", model.declaration)
                    }
                }
            }
        }

        // 实现类实现的契约可能来自依赖（可替换能力 / 第三方实现），补进模型集合：
        // 只参与 declare 与提供者侧分发器，不生成镜像 / 代理（api 工件里已有）。
        val external = dependencyContracts(resolver, main, models)
        val allModels = models + external

        // 句柄按 typeId 路由；同一个 id 出现两个类型时 Host 只能认第一个，必须提前报错
        allModels
            .filter { !it.isValue }
            .groupBy { it.id }
            .filter { (_, types) -> types.map { it.fqn }.distinct().size > 1 }
            .forEach { (id, types) ->
                logger.error(
                    "同一个 typeId `$id` 被多个 @PublicApi 类型使用：${types.joinToString { it.fqn }}",
                    types.first().declaration,
                )
            }
        val allProviders = singletonProviders(resolver, allModels, mainFqn)
        allProviders.flatMap { it.contracts }.forEach { it.providedSingleton = true }

        val unionProviders = unionProviders(resolver, allModels, mainFqn)

        directoryNeeds = apiDirectoryNeeds(allModels)
        models.filter { !it.manual && it.supported }.forEach { model ->
            writeGlue(model)
        }

        allProviders.forEach { provider ->
            provider.contracts.forEach { contract ->
                writeInterfaceDispatcher(contract, provider)
            }
        }
        unionProviders.forEach { provider -> writeUnionDispatcher(provider) }

        val dependencies = (declarations + handlerDeclarations)
            .mapNotNull { it.containingFile }
            .distinct()
            .toTypedArray()
        writeFile(
            fileName = "KeelPluginPublicApi",
            packageName = main.packageName.asString(),
            code = renderSetup(mainFqn, allModels, handlerEntries, allProviders, unionProviders),
            dependencies = dependencies,
        )
        emitInjector(
            mainFqn = mainFqn,
            targets = collectInjectTargets(
                resolver,
                localContracts = (
                    allProviders.flatMap { it.contracts } +
                        unionProviders.flatMap { it.contracts } +
                        allModels.filter { it.fqn == mainFqn && it.kind == Kind.PLUGIN }
                    ).map { it.fqn }.toSet(),
            ),
        )

        if (contractFirst) {
            // 契约在 api 工件里手写；本模块不再生成镜像。
            // 本地 @PublicApi 若出现在 CONTRACT_FIRST 构建里，说明模式用错了。
            models.filter { it.kind == Kind.INTERFACE && !it.manual }.forEach { model ->
                logger.error(
                    "CONTRACT_FIRST 构建里的 @PublicApi 契约应放在 api 模块：${model.fqn}",
                    model.declaration,
                )
            }
        } else if (apiDir != null) {
            emitApi(models, apiDir)
        } else if (models.any { !it.manual && it.kind != Kind.PLUGIN }) {
            logger.warn(
                "存在 @PublicApi 类型但本构建没有 api 工程；如需导出，创建 api/ 并配置 keel.api.dir",
                main,
            )
        }
    }

    /**
     * core / contract-first 模式：本模块就是 api 工件，没有 `@KeelPluginMain`。
     *
     * 契约已经是手写源码，这里只按 `@PublicApi` 生成消费方需要的 Key 与 Proxy；
     * 不生成镜像、分发器或单例访问器。落点由 `keel.api.dir` 指定（通常是构建目录，不入库）。
     */
    fun generateContracts(resolver: Resolver, apiDir: String?, providerDir: String? = null) {
        val declarations = resolver.getSymbolsWithAnnotation(PUBLIC_API)
            .filterIsInstance<KSClassDeclaration>()
            .filter {
                it.classKind == ClassKind.INTERFACE ||
                    it.classKind == ClassKind.CLASS ||
                    it.classKind == ClassKind.ENUM_CLASS
            }
            .distinctBy { it.qualifiedName?.asString() }
            .sortedBy { it.qualifiedName?.asString() }
            .toList()
        if (declarations.isEmpty()) return

        if (apiDir == null) {
            logger.warn(
                "CONTRACT_FIRST 模式需要 keel.api.dir 才能生成 proxy / Key",
                declarations.first(),
            )
            return
        }

        val sharedNames = declarations
            .filter { !isValueDeclaration(it) }
            .mapNotNull { declaration ->
                declaration.qualifiedName?.asString()
                    ?.let { it to declaration.simpleName.asString() }
            }
            .toMap()

        val models = declarations.mapNotNull { declaration ->
            val fqn = declaration.qualifiedName?.asString() ?: return@mapNotNull null
            val kind = when {
                isValueDeclaration(declaration) -> Kind.VALUE
                declaration.classKind == ClassKind.INTERFACE -> Kind.INTERFACE
                declaration.classKind == ClassKind.CLASS -> Kind.CLASS
                else -> return@mapNotNull null
            }
            if (kind == Kind.CLASS) {
                logger.error("CONTRACT_FIRST core 模式暂不支持 open class 契约：$fqn", declaration)
                return@mapNotNull null
            }
            val methods = if (kind == Kind.VALUE) {
                emptyList()
            } else {
                extractMethods(declaration, kind, sharedNames)
            }
            TypeModel(
                declaration = declaration,
                fqn = fqn,
                simpleName = declaration.simpleName.asString(),
                id = idOf(declaration) ?: fqn,
                kind = kind,
                manual = false,
                supported = methods != null,
                methods = methods ?: emptyList(),
                localProperties = if (methods == null) {
                    emptyList()
                } else {
                    localMembers(declaration, kind)
                },
            )
        }

        emitContracts(models, apiDir)
        if (providerDir != null) emitProviders(resolver, models, providerDir)
    }

    /**
     * core 模式的提供者侧：实现类带 `@PublicApiProvider` 时，生成并集分发器与登记入口。
     *
     * impl 可能带任意构造器（如 `RequestContextImpl` 是每请求创建的），
     * 所以这里只生成 `register(directory, impl)`，由实例创建方在需要跨界时调用。
     */
    private fun emitProviders(
        resolver: Resolver,
        models: List<TypeModel>,
        dir: String,
    ) {
        val declarations = resolver.getSymbolsWithAnnotation(PUBLIC_API_PROVIDER)
            .filterIsInstance<KSClassDeclaration>()
            .filter { it.classKind == ClassKind.CLASS }
            .distinctBy { it.qualifiedName?.asString() }
            .sortedBy { it.qualifiedName?.asString() }
            .toList()
        if (declarations.isEmpty()) return

        val providers = declarations.mapNotNull { declaration ->
            val implFqn = declaration.qualifiedName?.asString() ?: return@mapNotNull null
            val contracts = providerContracts(declaration).mapNotNull { fqn ->
                models.firstOrNull { it.fqn == fqn && it.kind == Kind.INTERFACE }
                    ?: run {
                        logger.error("找不到 @PublicApiProvider 声明的契约：$fqn", declaration)
                        null
                    }
            }
            if (contracts.isEmpty()) return@mapNotNull null
            UnionProvider(
                declaration = declaration,
                implFqn = implFqn,
                simpleName = declaration.simpleName.asString(),
                contracts = contracts,
                useContext = false,
                usePlugin = false,
                singleton = false,
            )
        }
        if (providers.isEmpty()) return

        val root = java.io.File(dir)
        root.mkdirs()
        val lock = java.io.File(
            System.getProperty("java.io.tmpdir"),
            "keel-provider-${dir.hashCode()}.lock",
        )
        java.nio.channels.FileChannel.open(
            lock.toPath(),
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.WRITE,
        ).use { channel ->
            withFileLock(channel) {
                providers.forEach { provider ->
                    val packageDir = java.io.File(
                        root,
                        provider.implFqn.substringBeforeLast('.').replace('.', '/'),
                    )
                    writeApiFile(
                        packageDir,
                        "${provider.simpleName}Dispatcher.kt",
                        renderUnionDispatcher(provider),
                    )
                    writeApiFile(
                        packageDir,
                        "${provider.simpleName}Provider.kt",
                        renderProviderRegistrar(provider),
                    )
                }
            }
        }
    }

    /** core 模式的登记入口；每请求实例在跨界时调用，不在这里自动注册。 */
    private fun renderProviderRegistrar(provider: UnionProvider): String = buildString {
        val primary = provider.contracts.first()
        val extras = provider.contracts.drop(1)
        val needsDirectory = provider.contracts.flatMap { it.methods }.any { method ->
            method.result is Wire.Shared || method.params.any { it.wire is Wire.Shared }
        }

        appendLine(API_HEADER)
        appendLine("package ${provider.implFqn.substringBeforeLast('.')}")
        appendLine()
        appendLine("import moe.lolosia.keel.api.share.PublicApiDirectory")
        appendLine("import moe.lolosia.keel.api.share.SharedRef")
        appendLine()
        appendLine("/** 把 `${provider.implFqn}` 登记为共享对象；销毁实例的一方负责释放句柄。 */")
        appendLine("internal object ${provider.simpleName}Provider {")
        appendLine()
        appendLine("    fun register(directory: PublicApiDirectory, impl: ${provider.implFqn}): SharedRef =")
        appendLine("        directory.register(")
        appendLine("            instance = impl,")
        appendLine("            key = ${primary.packageName}.${apiKeyName(primary)},")
        val dispatcherArgs = if (needsDirectory) "impl, directory" else "impl"
        appendLine("            dispatcher = ${provider.simpleName}Dispatcher($dispatcherArgs),")
        if (extras.isNotEmpty()) {
            appendLine(
                "            interfaces = listOf(" +
                    extras.joinToString(", ") { "\"${escape(it.id)}\"" } + "),"
            )
        }
        appendLine("            singleton = false,")
        appendLine("        )")
        appendLine("}")
    }

    /** core 模式：只写 Key 与 Proxy，契约本身已经是源码。 */
    private fun emitContracts(models: List<TypeModel>, dir: String) {
        val targets = models.filter { it.kind == Kind.INTERFACE && it.supported }
        if (targets.isEmpty()) return

        val root = java.io.File(dir)
        root.mkdirs()
        val directoryNeeds = apiDirectoryNeeds(targets)
        // 三个 target 各跑一次 KSP，可能并发；用文件锁串行化
        val lock = java.io.File(
            System.getProperty("java.io.tmpdir"),
            "keel-api-${dir.hashCode()}.lock",
        )
        java.nio.channels.FileChannel.open(
            lock.toPath(),
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.WRITE,
        ).use { channel ->
            withFileLock(channel) {
                targets.forEach { model ->
                    val packageDir = java.io.File(root, model.packageName.replace('.', '/'))
                    writeApiFile(
                        packageDir,
                        "${model.simpleName}Key.kt",
                        renderApiKey(model),
                    )
                    writeApiFile(
                        packageDir,
                        "${model.simpleName}Proxy.kt",
                        renderApiProxy(model, directoryNeeds),
                    )
                }
            }
        }
    }

    // ---------------------------------- 单例提供者 ----------------------------------

    /**
     * 扫 `@Singleton` 实现类，找出它们提供的 `@PublicApi` 契约。
     *
     * 一个 typeId 只允许一个单例；重复时 Host 拒绝后到者，这里保持声明顺序。
     */
    private fun singletonProviders(
        resolver: Resolver,
        models: List<TypeModel>,
        mainFqn: String,
    ): List<SingletonProvider> =
        resolver.getSymbolsWithAnnotation(SINGLETON)
            .filterIsInstance<KSClassDeclaration>()
            .filter { it.classKind == ClassKind.CLASS }
            .distinctBy { it.qualifiedName?.asString() }
            .mapNotNull { declaration ->
                val implFqn = declaration.qualifiedName?.asString() ?: return@mapNotNull null
                // 插件本体已经由 @KeelPluginMain 自动登记，不需要再处理
                if (implFqn == mainFqn) return@mapNotNull null
                // 显式 provider 走多契约并集分发器，避免同一实例注册两次
                if (declaration.annotations.any { it.isNamed(PUBLIC_API_PROVIDER) }) {
                    return@mapNotNull null
                }
                val implType = declaration.asStarProjectedType()
                val contracts = models.filter { model ->
                    model.kind == Kind.INTERFACE &&
                        runCatching {
                            model.declaration.asStarProjectedType().isAssignableFrom(implType)
                        }.getOrDefault(false)
                }
                if (contracts.isEmpty()) {
                    logger.warn(
                        "@Singleton 类没有实现任何 @PublicApi 接口：$implFqn",
                        declaration,
                    )
                    return@mapNotNull null
                }
                val injection = providerInjection(declaration, mainFqn) ?: return@mapNotNull null
                SingletonProvider(
                    declaration = declaration,
                    implFqn = implFqn,
                    simpleName = declaration.simpleName.asString(),
                    contracts = contracts,
                    useContext = injection.first,
                    usePlugin = injection.second,
                )
            }
            .toList()

    /**
     * 实现类实现的、来自依赖（klib）的 `@PublicApi` 接口。
     *
     * 可替换能力（如 rbac）的契约由框架的 api 工件提供，第三方实现只依赖该工件；
     * 这类契约不在本模块源码里，按注解扫描不到，需要顺着 `@Singleton` 实现类的父类型
     * 反向收集。只生成提供者侧分发器与 declare，镜像 / 代理由 api 工件负责。
     */
    private fun dependencyContracts(
        resolver: Resolver,
        main: KSClassDeclaration,
        local: List<TypeModel>,
    ): List<TypeModel> {
        val known = local.mapTo(mutableSetOf()) { it.fqn }
        val result = mutableListOf<TypeModel>()
        val impls = (
            resolver.getSymbolsWithAnnotation(SINGLETON)
                .filterIsInstance<KSClassDeclaration>()
                .filter { it.classKind == ClassKind.CLASS }
                .toList() +
                resolver.getSymbolsWithAnnotation(PUBLIC_API_PROVIDER)
                    .filterIsInstance<KSClassDeclaration>()
                    .filter { it.classKind == ClassKind.CLASS }
                    .toList() +
                main
            ).distinctBy { it.qualifiedName?.asString() }
        impls.forEach { impl ->
            collectSupertypes(impl).forEach { declaration ->
                if (declaration.classKind != ClassKind.INTERFACE) return@forEach
                val fqn = declaration.qualifiedName?.asString() ?: return@forEach
                if (!known.add(fqn)) return@forEach
                // 本模块的契约已在 local 里；有源码声明的也不属于「依赖契约」
                if (declaration.containingFile != null) return@forEach
                if (declaration.annotations.none { it.isNamed(PUBLIC_API) }) return@forEach
                val methods = extractMethods(declaration, Kind.INTERFACE, emptyMap()) ?: return@forEach
                result += TypeModel(
                    declaration = declaration,
                    fqn = fqn,
                    simpleName = declaration.simpleName.asString(),
                    id = idOf(declaration) ?: fqn,
                    kind = Kind.INTERFACE,
                    manual = false,
                    supported = true,
                    methods = methods,
                    localProperties = localMembers(declaration, Kind.INTERFACE),
                    external = true,
                )
            }
        }
        return result
    }

    /**
     * `@PublicApiProvider(vararg contracts)` 声明的实现。
     *
     * 契约可能来自依赖（klib），按注解里的 KClass 参数反查已经收集好的模型；
     * 构造注入规则与 `@Singleton` 相同。
     */
    private fun unionProviders(
        resolver: Resolver,
        models: List<TypeModel>,
        mainFqn: String,
    ): List<UnionProvider> =
        resolver.getSymbolsWithAnnotation(PUBLIC_API_PROVIDER)
            .filterIsInstance<KSClassDeclaration>()
            .filter { it.classKind == ClassKind.CLASS }
            .distinctBy { it.qualifiedName?.asString() }
            .mapNotNull { declaration ->
                val implFqn = declaration.qualifiedName?.asString() ?: return@mapNotNull null
                val contracts = providerContracts(declaration).mapNotNull { fqn ->
                    models.firstOrNull { it.fqn == fqn && it.kind == Kind.INTERFACE }
                        ?: run {
                            logger.error("找不到 @PublicApiProvider 声明的契约：$fqn", declaration)
                            null
                        }
                }
                if (contracts.isEmpty()) return@mapNotNull null
                val injection = providerInjection(declaration, mainFqn) ?: return@mapNotNull null
                UnionProvider(
                    declaration = declaration,
                    implFqn = implFqn,
                    simpleName = declaration.simpleName.asString(),
                    contracts = contracts,
                    useContext = injection.first,
                    usePlugin = injection.second,
                    singleton = declaration.annotations.any { it.isNamed(SINGLETON) },
                )
            }
            .toList()

    /** 解析 `@PublicApiProvider` 的 vararg 契约参数（KSP 给的是 `KSType` 或 `List<KSType>`）。 */
    private fun providerContracts(declaration: KSClassDeclaration): List<String> {
        val provider = declaration.annotations
            .firstOrNull { it.isNamed(PUBLIC_API_PROVIDER) }
            ?: return emptyList()
        return provider.arguments
            .flatMap { argument ->
                when (val value = argument.value) {
                    is List<*> -> value.filterIsInstance<KSType>()
                    is KSType -> listOf(value)
                    else -> emptyList()
                }
            }
            .mapNotNull { type -> type.declaration.qualifiedName?.asString() }
            .distinct()
    }

    private fun writeUnionDispatcher(provider: UnionProvider) {
        writeFile(
            fileName = "${provider.simpleName}Dispatcher",
            packageName = provider.implFqn.substringBeforeLast('.'),
            code = renderUnionDispatcher(provider),
            dependencies = listOfNotNull(provider.declaration.containingFile).toTypedArray(),
        )
    }

    /** 多契约并集分发器：句柄按实例登记，所有契约方法都从这里分发。 */
    private fun renderUnionDispatcher(provider: UnionProvider): String = buildString {
        val methods = provider.contracts.flatMap { it.methods }.distinctBy { it.name }
        val naming = provider.contracts.first()
        val usesValue = methods.any { it.params.isNotEmpty() || it.result !is Wire.Unit }
        val usesShared = methods.any { method ->
            method.params.any { it.wire is Wire.Shared } || method.result is Wire.Shared
        }
        val usesArgs = methods.any { it.params.size > 1 }
        val needsDirectory = methods.any { method ->
            method.result is Wire.Shared || method.params.any { it.wire is Wire.Shared }
        }

        appendLine("// 由 keel-plugin-ksp 生成，不要手改。")
        appendLine("package ${provider.implFqn.substringBeforeLast('.')}")
        appendLine()
        if (usesArgs) appendLine("import kotlinx.serialization.Serializable")
        if (usesValue) appendLine("import kotlinx.serialization.serializer")
        if (usesSharedList(methods)) appendLine("import kotlinx.serialization.builtins.ListSerializer")
        appendLine("import moe.lolosia.keel.api.service.ServiceWire")
        if (needsDirectory) appendLine("import moe.lolosia.keel.api.share.PublicApiDirectory")
        appendLine("import moe.lolosia.keel.api.share.PublicApiDispatcher")
        if (usesShared) appendLine("import moe.lolosia.keel.api.share.SharedRef")
        if (methods.any { it.result is Wire.Flow }) {
            appendLine("import moe.lolosia.keel.api.share.SharedStreamRef")
            appendLine("import moe.lolosia.keel.api.share.SharedStreams")
        }
        appendLine()
        methods.filter { it.params.size > 1 }.forEach { method ->
            appendLine(renderArgsClass(argsClassName(naming, method, "Dispatch"), method))
            appendLine()
        }
        appendLine(
            "/** `${provider.implFqn}` 的提供者侧分发器；覆盖 " +
                provider.contracts.joinToString { it.fqn } + "。 */"
        )
        val directory = if (needsDirectory) ", private val directory: PublicApiDirectory" else ""
        appendLine("internal class ${provider.simpleName}Dispatcher(")
        appendLine("    private val impl: ${provider.implFqn}$directory,")
        appendLine(") : PublicApiDispatcher {")
        appendLine()
        appendLine("    override val typeId: String = \"${escape(naming.id)}\"")
        appendLine()
        appendLine("    override suspend fun dispatch(")
        appendLine("        handle: Long,")
        appendLine("        method: String,")
        appendLine("        payload: ByteArray,")
        appendLine("        callerModule: Long,")
        appendLine("        overrides: Set<String>,")
        appendLine("    ): ByteArray = when (method) {")
        methods.forEach { method ->
            appendLine("        \"${method.name}\" -> {")
            append(decodeParams(naming, method, "Dispatch", "            "))
            append(ownerCall(method, "            "))
            appendLine("        }")
            appendLine()
        }
        appendLine(
            "        else -> throw IllegalArgumentException(\"${provider.simpleName} 没有方法 \$method\")"
        )
        appendLine("    }")
        appendLine("}")
    }

    /** 递归收集父类型（按 FQN 去重），只取声明本身，不解析成员。 */
    private fun collectSupertypes(declaration: KSClassDeclaration): List<KSClassDeclaration> {
        val seen = mutableSetOf<String>()
        val result = mutableListOf<KSClassDeclaration>()
        fun walk(type: KSType) {
            val target = type.declaration as? KSClassDeclaration ?: return
            val fqn = target.qualifiedName?.asString() ?: return
            if (!seen.add(fqn)) return
            result += target
            target.superTypes.forEach { walk(it.resolve()) }
        }
        declaration.superTypes.forEach { walk(it.resolve()) }
        return result
    }

    /** `@Singleton` 实现的构造注入：无参 / `PluginContext` / 插件本体。 */
    private fun providerInjection(
        declaration: KSClassDeclaration,
        mainFqn: String,
    ): Pair<Boolean, Boolean>? {
        val parameters = declaration.primaryConstructor?.parameters.orEmpty()
        if (parameters.isEmpty()) return false to false
        if (parameters.size == 1) {
            val type = parameters.single().type.resolve().declaration.qualifiedName?.asString()
            when (type) {
                PLUGIN_CONTEXT -> return true to false
                mainFqn -> return false to true
            }
        }
        logger.error(
            "@Singleton 类的构造器必须是 () / (PluginContext) / (插件本体)：${declaration.qualifiedName}",
            declaration,
        )
        return null
    }

    private fun writeInterfaceDispatcher(model: TypeModel, provider: SingletonProvider) {
        writeFile(
            fileName = "${model.simpleName}Dispatcher",
            packageName = model.packageName,
            code = renderInterfaceDispatcher(model, provider.implFqn),
            dependencies = listOfNotNull(
                model.declaration.containingFile,
                provider.declaration.containingFile,
            ).distinct().toTypedArray(),
        )
    }

    // ---------------------------------- 模型提取 ----------------------------------

    private fun extractMethods(
        declaration: KSClassDeclaration,
        kind: Kind,
        shared: Map<String, String>,
    ): List<Method>? {
        if (kind == Kind.CLASS && Modifier.OPEN !in declaration.modifiers) {
            logger.error("@PublicApi 类必须 open，才能生成代理与影子：${declaration.qualifiedName}", declaration)
            return null
        }

        val functions = contractFunctions(declaration, kind)
            .filter { function ->
                function.simpleName.asString() != "<init>" &&
                    function.simpleName.asString() !in ANY_METHODS &&
                    function.extensionReceiver == null &&
                    function.typeParameters.isEmpty() &&
                    function.visibility() == Visibility.PUBLIC &&
                    function.annotations.none { it.isNamed(LOCAL_MEMBER) }
            }
            .filter { function ->
                when (kind) {
                    Kind.PLUGIN -> function.annotations.any { it.isNamed(PUBLIC_API) }
                    Kind.CLASS -> isOverridable(function)
                    Kind.INTERFACE -> true
                    Kind.VALUE -> false
                }
            }
            .toList()

        if (functions.map { it.simpleName.asString() }.distinct().size != functions.size) {
            logger.error("暂不支持重载的 @PublicApi 方法：${declaration.qualifiedName}", declaration)
            return null
        }

        val methods = mutableListOf<Method>()
        for (function in functions) {
            if (Modifier.INLINE in function.modifiers) {
                logger.error("@PublicApi 方法不能是 inline：${function.qualifiedName}", function)
                return null
            }
            val params = function.parameters.mapIndexed { index, parameter ->
                if (parameter.isVararg) {
                    logger.error("@PublicApi 方法不能有 vararg：${function.qualifiedName}", function)
                    return null
                }
                val type = parameter.type.resolve()
                val wire = wireOf(type, shared)
                if (wire == null) {
                    logger.error("不支持的参数类型 ${type.render()}：${function.qualifiedName}", function)
                    return null
                }
                if (wire is Wire.Flow) {
                    logger.error("Flow 只能作为返回值：${function.qualifiedName}", function)
                    return null
                }
                if (wire is Wire.Shared && function.parameters.size > 1) {
                    // 多参包成 Args DTO，共享对象无法按值序列化；契约里请拆成单参方法
                    logger.error(
                        "共享类型参数不能与其它参数混用：${function.qualifiedName}",
                        function,
                    )
                    return null
                }
                Param(parameter.name?.asString() ?: "arg$index", type.render(), wire)
            }

            val resultType = function.returnType?.resolve() ?: run {
                logger.error("无法解析返回类型：${function.qualifiedName}", function)
                return null
            }
            val result = wireOf(resultType, shared)
            if (result == null) {
                logger.error("不支持的返回类型 ${resultType.render()}：${function.qualifiedName}", function)
                return null
            }
            if (result is Wire.Flow && kind == Kind.CLASS) {
                logger.error(
                    "@PublicApi 类暂不支持返回 Flow（跨插件继承的镜像无法生成流）：${function.qualifiedName}",
                    function,
                )
                return null
            }

            methods += Method(
                name = function.simpleName.asString(),
                suspend = Modifier.SUSPEND in function.modifiers,
                open = kind != Kind.PLUGIN && isOverridable(function),
                params = params,
                result = result,
                resultFqn = resultType.render(),
            )
        }
        return methods
    }

    /**
     * 接口契约的有效方法集合。
     *
     * 接口要求代理实现全部抽象成员，所以必须展开父接口（`WebContext : Context`）；
     * 类 / 插件仍只看自己声明的成员，避免把基类实现重复导出。
     * 生成器不支持重载，按方法名去重，派生接口的覆盖优先。
     */
    private fun contractFunctions(
        declaration: KSClassDeclaration,
        kind: Kind,
    ): List<KSFunctionDeclaration> {
        val functions = if (kind == Kind.INTERFACE) {
            declaration.getAllFunctions().toList()
        } else {
            declaration.getDeclaredFunctions().toList()
        }
        val self = declaration.qualifiedName?.asString()
        return functions
            .sortedByDescending { it.parentDeclaration?.qualifiedName?.asString() == self }
            .distinctBy { it.simpleName.asString() }
    }

    /**
     * 契约里的本地成员：标 `@LocalMember`，不进入跨边界分发。
     *
     * 方法只要有默认实现就不需要代理接管；属性必须是可空 `var`，
     * 生成的代理才能写成 `override var x: T? = null`。
     * 接口同样展开父接口，`WebRequestComponent` 才能拿到 `Component.context`。
     */
    private fun localMembers(
        declaration: KSClassDeclaration,
        kind: Kind,
    ): List<LocalProperty> {
        contractFunctions(declaration, kind)
            .filter { function -> function.annotations.any { it.isNamed(LOCAL_MEMBER) } }
            .forEach { function ->
                if (function.isAbstract) {
                    logger.error(
                        "@LocalMember 方法必须带默认实现：${function.qualifiedName}",
                        function,
                    )
                }
            }
        val properties = if (kind == Kind.INTERFACE) {
            declaration.getAllProperties().toList()
        } else {
            declaration.getDeclaredProperties().toList()
        }
        val self = declaration.qualifiedName?.asString()
        return properties
            .sortedByDescending { it.parentDeclaration?.qualifiedName?.asString() == self }
            .distinctBy { it.simpleName.asString() }
            .filter { property ->
                property.annotations.any { it.isNamed(LOCAL_MEMBER) } &&
                    property.visibility() == Visibility.PUBLIC
            }
            .mapNotNull { property ->
                val name = property.simpleName.asString()
                if (!property.isMutable) {
                    logger.error("@LocalMember 属性必须是 var：$name", property)
                    return@mapNotNull null
                }
                val type = property.type.resolve()
                if (!type.isMarkedNullable) {
                    logger.error("@LocalMember 属性必须是可空类型：$name", property)
                    return@mapNotNull null
                }
                LocalProperty(name, type.render())
            }
            .toList()
    }

    private fun wireOf(type: KSType, shared: Map<String, String>): Wire? {
        val name = type.declaration.qualifiedName?.asString() ?: return null
        if (name == UNIT) return if (type.isMarkedNullable) null else Wire.Unit

        if (name == FLOW) {
            if (type.isMarkedNullable) return null
            val elementType = type.arguments.singleOrNull()?.type?.resolve() ?: return null
            val element = wireOf(elementType, shared) ?: return null
            if (element is Wire.Flow || element is Wire.Shared || element is Wire.Unit) return null
            return Wire.Flow(element, raw = element.isByteArray())
        }

        val sharedSimple = shared[name]
        if (sharedSimple != null) {
            // 共享对象按句柄传；可空单值用句柄 0 表示 null
            if (type.arguments.isNotEmpty()) return null
            return Wire.Shared(
                fqn = name,
                proxy = sharedProxy(name, sharedSimple),
                nullable = type.isMarkedNullable,
            )
        }

        // 共享对象列表：线格式是 List<SharedRef>，消费方按元素类型构造代理
        if (name == LIST) {
            val element = type.arguments.singleOrNull()?.type?.resolve() ?: return null
            val elementName = element.declaration.qualifiedName?.asString() ?: return null
            val elementSimple = shared[elementName]
            if (elementSimple != null && !element.isMarkedNullable && element.arguments.isEmpty()) {
                return Wire.Shared(
                    fqn = elementName,
                    proxy = sharedProxy(elementName, elementSimple),
                    list = true,
                )
            }
        }

        return if (isValueType(type)) Wire.Value(type.render()) else null
    }

    /** `@Serializable` 值类型的白名单：基本类型、枚举、DTO、集合（递归）与可空。 */
    private fun isValueType(type: KSType): Boolean {
        val declaration = type.declaration as? KSClassDeclaration ?: return false
        val name = declaration.qualifiedName?.asString() ?: return false

        if (type.arguments.isNotEmpty()) {
            if (name !in COLLECTIONS) return false
            return type.arguments.all { argument ->
                val resolved = argument.type?.resolve() ?: return@all false
                isValueType(resolved)
            }
        }
        return when {
            name in PRIMITIVES -> true
            declaration.classKind == ClassKind.ENUM_CLASS -> true
            name.startsWith("kotlin.Function") -> false
            declaration.classKind == ClassKind.CLASS -> isSerializable(declaration)
            else -> false
        }
    }

    private fun isOverridable(function: KSFunctionDeclaration): Boolean {
        if (Modifier.FINAL in function.modifiers) return false
        return Modifier.OPEN in function.modifiers ||
            Modifier.ABSTRACT in function.modifiers ||
            Modifier.OVERRIDE in function.modifiers
    }

    private fun KSDeclaration.visibility(): Visibility = when {
        Modifier.PRIVATE in modifiers -> Visibility.PRIVATE
        Modifier.PROTECTED in modifiers -> Visibility.PROTECTED
        Modifier.INTERNAL in modifiers -> Visibility.INTERNAL
        else -> Visibility.PUBLIC
    }

    // ---------------------------------- 渲染 ----------------------------------

    // ---------------------------------- api 工件（构建目录） ----------------------------------

    /**
     * 把 api 侧需要的镜像 / 代理 / Key / 访问器直接写进 `keel.api.dir` 指向的构建目录。
     *
     * KSP 的 `CodeGenerator` 只能写当前编译输出（在 KMP 里是目标 fragment，common 代码看不到），
     * 所以这里用普通文件写入；落点由 `keel.api.dir` 指定（`build/generated/keel/api`），
     * 由 api 子工程作为源集读入，**不随仓库提交**。
     * 接口与 DTO 的镜像直接搬 impl 的源文件（保留默认值 / `@SerialName` / KDoc），
     * 共享类渲染成无状态桩；代理 / Key / 访问器按需生成。
     * 已存在且不是生成物的文件绝不覆盖。
     */
    private fun emitApi(models: List<TypeModel>, dir: String) {
        val targets = models.filter { !it.manual && it.supported }
        if (targets.isEmpty()) return

        val root = java.io.File(dir)
        root.mkdirs()
        val directoryNeeds = apiDirectoryNeeds(targets)
        // 三个 target 各跑一次 KSP，可能并发；用文件锁串行化
        val lock = java.io.File(
            System.getProperty("java.io.tmpdir"),
            "keel-api-${dir.hashCode()}.lock",
        )
        java.nio.channels.FileChannel.open(
            lock.toPath(),
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.WRITE,
        ).use { channel ->
            withFileLock(channel) {
                targets.forEach { model ->
                    val packageDir = java.io.File(root, model.packageName.replace('.', '/'))
                    // DTO：只镜像类型本身，不生成 Key / 代理 / 访问器
                    if (model.isValue) {
                        emitSourceMirror(model, packageDir)
                        return@forEach
                    }
                    if (model.kind == Kind.INTERFACE) {
                        emitSourceMirror(model, packageDir)
                    } else {
                        writeApiFile(
                            packageDir,
                            "${model.simpleName}.kt",
                            renderApiMirror(model, directoryNeeds),
                        )
                    }
                    val keyWritten = writeApiFile(
                        packageDir,
                        "${model.simpleName}Key.kt",
                        renderApiKey(model),
                    )
                    val proxyWritten = writeApiFile(
                        packageDir,
                        "${model.simpleName}Proxy.kt",
                        renderApiProxy(model, directoryNeeds),
                    )
                    if (!model.singleton) return@forEach
                    if (!keyWritten || !proxyWritten) {
                        logger.warn(
                            "api 的 Key / Proxy 被手写占用，跳过访问器：${model.fqn}",
                            model.declaration,
                        )
                        return@forEach
                    }
                    writeApiFile(
                        packageDir,
                        "${model.simpleName}Accessor.kt",
                        renderApiAccessor(model, directoryNeeds),
                    )
                }
            }
        }
    }

    /**
     * 把 impl 的声明源文件原样搬进 api。
     *
     * KSP 读不到默认值表达式，只有搬源码才能保住 `page(pageNo: Int = 1, ...)`
     * 这类默认参数与 `@SerialName`；因此要求一个源文件只放一个顶层声明。
     */
    private fun emitSourceMirror(model: TypeModel, packageDir: java.io.File): Boolean {
        val containing = model.declaration.containingFile ?: run {
            logger.error("@PublicApi 镜像只能从源码生成：${model.fqn}", model.declaration)
            return false
        }
        if (containing.declarations.count() != 1) {
            logger.error(
                "@PublicApi 镜像要求源文件只有一个顶层声明：${containing.filePath}",
                model.declaration,
            )
            return false
        }
        val source = java.io.File(containing.filePath)
        val text = runCatching { source.readText() }.getOrNull() ?: run {
            logger.error("读不到 @PublicApi 源文件：${source.path}", model.declaration)
            return false
        }
        val body = text.removePrefix("\uFEFF").trimStart()
        return writeApiFile(
            packageDir,
            "${model.simpleName}.kt",
            API_HEADER + "\n" + body.trimEnd() + "\n",
        )
    }

    private fun apiDirectoryNeeds(models: List<TypeModel>): Map<String, Boolean> {
        val needs = models.associate { it.fqn to false }.toMutableMap()
        var changed = true
        while (changed) {
            changed = false
            models.forEach { model ->
                if (needs[model.fqn] == true) return@forEach
                val value = model.methods.any { method ->
                    method.params.any { it.wire is Wire.Shared } ||
                        (method.result as? Wire.Shared)?.let { needs[it.fqn] == true } == true
                }
                if (value) {
                    needs[model.fqn] = true
                    changed = true
                }
            }
        }
        return needs
    }

    private fun renderApiMirror(
        model: TypeModel,
        directoryNeeds: Map<String, Boolean>,
    ): String = buildString {
        appendLine(API_HEADER)
        appendLine("package ${model.packageName}")
        appendLine()
        appendLine("import moe.lolosia.keel.api.annotation.PublicApi")
        if (model.singleton) appendLine("import moe.lolosia.keel.api.annotation.Singleton")
        val methods = if (model.kind == Kind.CLASS) {
            model.methods.filter { method ->
                val sharedParam = method.params.any { it.wire is Wire.Shared }
                val sharedResultNeedsDirectory =
                    (method.result as? Wire.Shared)?.let { directoryNeeds[it.fqn] == true } == true
                if (sharedParam || sharedResultNeedsDirectory) {
                    logger.warn(
                        "镜像方法需要 PublicApiDirectory，暂不支持，跳过：${model.fqn}.${method.name}",
                        model.declaration,
                    )
                    false
                } else {
                    true
                }
            }
        } else {
            model.methods
        }
        if (model.kind == Kind.CLASS) {
            val usesValue = methods.any { it.params.isNotEmpty() || it.result !is Wire.Unit }
            val usesShared = methods.any { it.result is Wire.Shared }
            val usesArgs = methods.any { it.params.size > 1 }
            if (usesArgs) appendLine("import kotlinx.serialization.Serializable")
            if (usesValue) appendLine("import kotlinx.serialization.serializer")
            if (usesSharedList(methods)) appendLine("import kotlinx.serialization.builtins.ListSerializer")
            appendLine("import moe.lolosia.keel.api.service.ServiceWire")
            appendLine("import moe.lolosia.keel.api.share.PublicApiBridge")
            appendLine("import moe.lolosia.keel.api.share.SharedProxy")
            if (usesShared) appendLine("import moe.lolosia.keel.api.share.SharedRef")
        }
        if (methods.any { it.result is Wire.Flow }) {
            appendLine("import kotlinx.coroutines.flow.Flow")
        }
        appendLine()
        appendLine("/** `${model.fqn}` 在 api 工件里的镜像；对应 impl 的同名类型。 */")
        appendLine("@PublicApi")
        if (model.singleton) appendLine("@Singleton")
        when (model.kind) {
            Kind.CLASS -> {
                methods.filter { it.params.size > 1 }.forEach { method ->
                    appendLine(renderArgsClass(argsClassName(model, method, "Mirror"), method))
                    appendLine()
                }
                appendLine("open class ${model.simpleName} : SharedProxy {")
                appendLine()
                appendLine("    /** Host 分配的句柄；由登记方在首次跨界登记后写入。 */")
                appendLine("    override var sharedHandle: Long = 0L")
                methods.forEach { method ->
                    appendLine()
                    appendLine(
                        "    open fun ${method.name}(${signature(method.params)}): ${method.resultFqn} {"
                    )
                    append(mirrorBody(model, method, "        "))
                    appendLine("    }")
                }
                appendLine("}")
            }
            else -> {
                appendLine("interface ${model.simpleName} {")
                methods.forEachIndexed { index, method ->
                    if (index > 0) appendLine()
                    appendLine(
                        "    ${if (method.suspend) "suspend " else ""}fun " +
                            "${method.name}(${signature(method.params)}): ${method.resultFqn}"
                    )
                }
                appendLine("}")
            }
        }
    }

    /** 镜像类的基类桩：只走 `base.*`，绝不调虚方法。 */
    private fun mirrorBody(model: TypeModel, method: Method, indent: String): String = buildString {
        val call = apiBridgeCall(model, method, "sharedHandle", "Mirror", "base.${method.name}")
        when (val result = method.result) {
            Wire.Unit -> appendLine("$indent$call")
            is Wire.Shared -> append(decodeSharedResult(result, call, indent, ""))
            else -> appendLine("${indent}return ServiceWire.decode(${serializer(result)}, $call)")
        }
    }

    private fun renderApiKey(model: TypeModel): String = buildString {
        appendLine(API_HEADER)
        appendLine("package ${model.packageName}")
        appendLine()
        appendLine("import moe.lolosia.keel.api.share.PublicApiKey")
        appendLine()
        appendLine("/** `${model.fqn}` 的跨插件类型 id；声明方与消费方必须一致。 */")
        appendLine("const val ${apiConstName(model)}: String = \"${escape(model.id)}\"")
        appendLine()
        appendLine("/** `${model.fqn}` 的查找键。 */")
        appendLine(
            "val ${apiKeyName(model)} = PublicApiKey<${model.simpleName}>(${apiConstName(model)})"
        )
    }

    private fun renderApiProxy(model: TypeModel, directoryNeeds: Map<String, Boolean>): String =
        buildString {
            appendLine(API_HEADER)
            appendLine("package ${model.packageName}")
            appendLine()

            val needsDirectory = directoryNeeds[model.fqn] == true
            val usesValue = model.methods.any { it.params.isNotEmpty() || it.result !is Wire.Unit }
            val usesShared = model.methods.any { method ->
                method.params.any { it.wire is Wire.Shared } || method.result is Wire.Shared
            }
            val usesArgs = model.methods.any { it.params.size > 1 }
            val flow = usesFlow(model.methods)
            if (usesArgs) appendLine("import kotlinx.serialization.Serializable")
            if (usesValue) appendLine("import kotlinx.serialization.serializer")
            if (usesSharedList(model.methods) || usesGenericFlow(model.methods)) {
                appendLine("import kotlinx.serialization.builtins.ListSerializer")
            }
            if (flow) {
                appendLine("import kotlinx.coroutines.NonCancellable")
                appendLine("import kotlinx.coroutines.flow.Flow")
                appendLine("import kotlinx.coroutines.flow.flow")
                appendLine("import kotlinx.coroutines.withContext")
            }
            appendLine("import moe.lolosia.keel.api.service.ServiceWire")
            appendLine("import moe.lolosia.keel.api.share.PublicApiBridge")
            if (needsDirectory) appendLine("import moe.lolosia.keel.api.share.PublicApiDirectory")
            if (usesShared) appendLine("import moe.lolosia.keel.api.share.SharedRef")
            if (flow) appendLine("import moe.lolosia.keel.api.share.SharedStreamRef")
            appendLine()

            model.methods.filter { it.params.size > 1 }.forEach { method ->
                appendLine(renderArgsClass(argsClassName(model, method, "Call"), method))
                appendLine()
            }
            appendLine("/** `${model.fqn}` 在消费方运行时里的代理。 */")
            val directory = if (needsDirectory) ", private val directory: PublicApiDirectory" else ""
            when (model.kind) {
                Kind.CLASS -> {
                    appendLine("class ${model.simpleName}Proxy(")
                    appendLine("    proxyHandle: Long$directory,")
                    appendLine(") : ${model.fqn}() {")
                    appendLine()
                    appendLine("    init {")
                    appendLine("        sharedHandle = proxyHandle")
                    appendLine("    }")
                }
                else -> {
                    appendLine("class ${model.simpleName}Proxy(")
                    appendLine("    private val proxyHandle: Long$directory,")
                    appendLine(") : ${model.fqn} {")
                    model.localProperties.forEach { property ->
                        appendLine()
                        appendLine("    override var ${property.name}: ${property.type} = null")
                    }
                }
            }

            val handle = if (model.kind == Kind.CLASS) "sharedHandle" else "proxyHandle"
            model.methods.forEach { method ->
                appendLine()
                appendLine(
                    "    override ${if (method.suspend) "suspend " else ""}fun " +
                        "${method.name}(${signature(method.params)}): ${method.resultFqn} {"
                )
                val call = if (method.suspend) {
                    apiBridgeCallAsync(model, method, handle, "Call")
                } else {
                    apiBridgeCall(model, method, handle, "Call")
                }
                when (val result = method.result) {
                    Wire.Unit -> appendLine("        $call")
                    is Wire.Shared -> {
                        val extra = if (directoryNeeds[result.fqn] == true) ", directory" else ""
                        append(decodeSharedResult(result, call, "        ", extra))
                    }
                    is Wire.Flow ->
                        append(flowProxyBody(model, method, result, handle, "        "))
                    else -> appendLine(
                        "        return ServiceWire.decode(${serializer(result)}, $call)"
                    )
                }
                appendLine("    }")
            }
            appendLine("}")
        }

    private fun apiBridgeCall(
        model: TypeModel,
        method: Method,
        handle: String,
        argsSuffix: String,
        lineName: String = method.name,
    ): String {
        val payload = payloadExpression(model, method, argsSuffix)
        return "PublicApiBridge.call(" +
            "$handle, \"${escape(model.id)}\", \"${escape(lineName)}\", $payload)"
    }

    /**
     * `suspend` 方法的代理不阻塞调用线程：走 [PublicApiBridge.callAsync]。
     *
     * 它同时让嵌套调用继承协程上下文里的 `CallContext`（root / parent callId），
     * Host 才能沿调用树传播 RST。
     */
    private fun apiBridgeCallAsync(
        model: TypeModel,
        method: Method,
        handle: String,
        argsSuffix: String,
        lineName: String = method.name,
    ): String {
        val payload = payloadExpression(model, method, argsSuffix)
        return "PublicApiBridge.callAsync(" +
            "$handle, \"${escape(model.id)}\", \"${escape(lineName)}\", $payload)"
    }

    /** 参数载荷：0 参空字节，单参直接编码，多参包一层生成的 Args DTO。 */
    private fun payloadExpression(model: TypeModel, method: Method, argsSuffix: String): String {
        if (method.params.isEmpty()) return "ByteArray(0)"
        if (method.params.size > 1) {
            val argsName = argsClassName(model, method, argsSuffix)
            val init = method.params.joinToString(", ") { "${it.name} = ${it.name}" }
            return "ServiceWire.encode(serializer<$argsName>(), $argsName($init))"
        }
        val param = method.params.single()
        return when (val wire = param.wire) {
            is Wire.Shared -> encodeSharedParam(wire, param.name)
            else -> "ServiceWire.encode(${serializer(wire)}, ${param.name})"
        }
    }

    private fun renderApiAccessor(model: TypeModel, directoryNeeds: Map<String, Boolean>): String =
        buildString {
            val needsDirectory = directoryNeeds[model.fqn] == true
            val name = apiAccessorName(model)
            val proxy = if (needsDirectory) {
                "${model.simpleName}Proxy(it, directory)"
            } else {
                "${model.simpleName}Proxy(it)"
            }
            appendLine(API_HEADER)
            appendLine("package ${model.packageName}")
            appendLine()
            appendLine("import moe.lolosia.keel.api.PluginContext")
            appendLine()
            appendLine("/** 声明方插件 `${model.fqn}` 的单例访问器；提供者未启用时抛异常。 */")
            appendLine("val PluginContext.$name: ${model.simpleName}")
            appendLine("    get() {")
            if (needsDirectory) appendLine("        val directory = publicApi")
            appendLine("        return publicApi.requireInstance(${apiKeyName(model)}) { $proxy }")
            appendLine("    }")
            appendLine()
            appendLine("/** 同 [${name}]；提供者未启用时返回 null（可替换能力按缺席降级时用它）。 */")
            appendLine("val PluginContext.${name}OrNull: ${model.simpleName}?")
            appendLine("    get() {")
            if (needsDirectory) appendLine("        val directory = publicApi")
            appendLine("        return publicApi.getInstance(${apiKeyName(model)}) { $proxy }")
            appendLine("    }")
        }

    /**
     * 跨进程 / 跨 target 串行化 api 生成目录。
     *
     * 同一 JVM 里多个 KSP worker 同时锁同一个文件会抛 `OverlappingFileLockException`，
     * 所以用 `tryLock` 轮询而不是阻塞 `lock()`。
     */
    private fun <T> withFileLock(channel: java.nio.channels.FileChannel, block: () -> T): T {
        val deadline = System.currentTimeMillis() + 180_000
        while (true) {
            val lock = try {
                channel.tryLock()
            } catch (_: java.nio.channels.OverlappingFileLockException) {
                null
            }
            if (lock != null) {
                return try {
                    block()
                } finally {
                    lock.release()
                }
            }
            check(System.currentTimeMillis() < deadline) { "等待 api 生成目录锁超时：$channel" }
            Thread.sleep(50)
        }
    }

    private fun writeApiFile(dir: java.io.File, name: String, code: String): Boolean {
        val file = java.io.File(dir, name)
        if (file.isFile && !file.readText().startsWith(API_HEADER)) {
            logger.warn("api 文件已存在且不是生成物，跳过：${file.path}")
            return false
        }
        dir.mkdirs()
        val tmp = java.io.File.createTempFile(name, ".tmp", dir)
        tmp.writeText(code)
        val target = file.toPath()
        try {
            java.nio.file.Files.move(
                tmp.toPath(),
                target,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Throwable) {
            java.nio.file.Files.move(
                tmp.toPath(),
                target,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        }
        return true
    }

    private fun apiConstName(model: TypeModel): String =
        "${screamingSnake(model.simpleName)}_TYPE_ID"

    private fun apiKeyName(model: TypeModel): String = "${model.simpleName}Key"

    private fun apiAccessorName(model: TypeModel): String =
        model.simpleName.replaceFirstChar { it.lowercaseChar() }

    private fun screamingSnake(name: String): String = buildString {
        name.forEachIndexed { index, char ->
            if (char.isUpperCase() && index > 0 && !name[index - 1].isUpperCase()) {
                append('_')
            }
            append(char.uppercaseChar())
        }
    }

    private fun writeGlue(model: TypeModel) {
        if (model.isValue) return
        if (model.kind != Kind.PLUGIN) {
            writeFile(
                fileName = "${model.simpleName}Proxy",
                packageName = model.packageName,
                code = renderProxy(model),
                dependencies = listOfNotNull(model.declaration.containingFile).toTypedArray(),
            )
        }
        if (model.kind == Kind.CLASS) {
            writeFile(
                fileName = "${model.simpleName}Shadow",
                packageName = model.packageName,
                code = renderShadow(model),
                dependencies = listOfNotNull(model.declaration.containingFile).toTypedArray(),
            )
        }
        if (model.kind != Kind.INTERFACE) {
            writeFile(
                fileName = "${model.simpleName}Dispatcher",
                packageName = model.packageName,
                code = renderDispatcher(model),
                dependencies = listOfNotNull(model.declaration.containingFile).toTypedArray(),
            )
        }
    }

    private fun renderProxy(model: TypeModel): String = buildString {
        val needsDirectory = directoryNeeds[model.fqn] == true
        appendLine("// 由 keel-plugin-ksp 生成，不要手改。")
        appendLine("package ${model.packageName}")
        appendLine()
        val usesValue = model.methods.any { it.params.isNotEmpty() || it.result !is Wire.Unit }
        val usesShared = model.methods.any {
            it.params.any { param -> param.wire is Wire.Shared } || it.result is Wire.Shared
        }
        val usesArgs = model.methods.any { it.params.size > 1 }
        val flow = usesFlow(model.methods)
        if (usesArgs) appendLine("import kotlinx.serialization.Serializable")
        if (usesValue) appendLine("import kotlinx.serialization.serializer")
        if (usesSharedList(model.methods) || usesGenericFlow(model.methods)) {
            appendLine("import kotlinx.serialization.builtins.ListSerializer")
        }
        if (flow) {
            appendLine("import kotlinx.coroutines.NonCancellable")
            appendLine("import kotlinx.coroutines.flow.Flow")
            appendLine("import kotlinx.coroutines.flow.flow")
            appendLine("import kotlinx.coroutines.withContext")
        }
        appendLine("import moe.lolosia.keel.api.service.ServiceWire")
        appendLine("import moe.lolosia.keel.api.share.PublicApiBridge")
        if (needsDirectory) appendLine("import moe.lolosia.keel.api.share.PublicApiDirectory")
        if (usesShared) appendLine("import moe.lolosia.keel.api.share.SharedRef")
        if (flow) appendLine("import moe.lolosia.keel.api.share.SharedStreamRef")
        appendLine()
        model.methods.filter { it.params.size > 1 }.forEach { method ->
            appendLine(renderArgsClass(argsClassName(model, method, "Call"), method))
            appendLine()
        }
        appendLine("/** `${model.fqn}` 的本地代理。 */")
        val superType = if (model.kind == Kind.INTERFACE) model.fqn else "${model.fqn}()"
        val directory = if (needsDirectory) ", private val directory: PublicApiDirectory" else ""
        appendLine("internal class ${model.simpleName}Proxy(private val proxyHandle: Long$directory) : $superType {")
        if (model.kind == Kind.INTERFACE) {
            model.localProperties.forEach { property ->
                appendLine()
                appendLine("    override var ${property.name}: ${property.type} = null")
            }
        }
        model.methods.forEach { method ->
            appendLine()
            appendLine(
                "    override ${if (method.suspend) "suspend " else ""}fun " +
                    "${method.name}(${signature(method.params)}): ${method.resultFqn} {"
            )
            append(proxyBody(model, method, "        "))
            appendLine("    }")
        }
        appendLine("}")
    }

    private fun proxyBody(model: TypeModel, method: Method, indent: String): String = buildString {
        val call = if (method.suspend) bridgeCallAsync(model, method) else bridgeCall(model, method)
        when (val result = method.result) {
            Wire.Unit -> appendLine("$indent$call")
            is Wire.Shared -> {
                val extra = if (directoryNeeds[result.fqn] == true) ", directory" else ""
                append(decodeSharedResult(result, call, "$indent ", extra))
            }
            is Wire.Flow -> append(flowProxyBody(model, method, result, "proxyHandle", indent))
            else -> appendLine("$indent return ServiceWire.decode(${serializer(result)}, $call)")
        }
    }

    /**
     * 代理侧的流方法：返回冷 `flow`，收集时才打开流。
     *
     * `ByteArray` 直接 emit 原始块；泛型元素按 owner 编好的 `List<T>` 批解码后逐个 emit。
     * `finally` 用 `NonCancellable` 关闭，避免取消路径漏掉 owner 侧会话。
     */
    private fun flowProxyBody(
        model: TypeModel,
        method: Method,
        result: Wire.Flow,
        handleExpr: String,
        indent: String,
    ): String = buildString {
        val payload = payloadExpression(model, method, "Call")
        val open = "PublicApiBridge.callAsync(" +
            "$handleExpr, \"${escape(model.id)}\", \"${method.name}\", $payload)"
        appendLine("${indent}return flow {")
        appendLine("$indent    val ref = ServiceWire.decode(SharedStreamRef.serializer(), $open)")
        appendLine("$indent    try {")
        appendLine("$indent        while (true) {")
        appendLine("$indent            val chunk = PublicApiBridge.pullStream(ref)")
        appendLine("$indent            if (chunk.eof) break")
        if (result.raw) {
            appendLine("$indent            if (chunk.bytes.isNotEmpty()) emit(chunk.bytes)")
        } else {
            appendLine("$indent            if (chunk.bytes.isEmpty()) continue")
            appendLine(
                "$indent            for (item in ServiceWire.decode(" +
                    "ListSerializer(${serializer(result.element)}), chunk.bytes)) {"
            )
            appendLine("$indent                emit(item)")
            appendLine("$indent            }")
        }
        appendLine("$indent        }")
        appendLine("$indent    } finally {")
        appendLine("$indent        withContext(NonCancellable) { PublicApiBridge.closeStream(ref) }")
        appendLine("$indent    }")
        appendLine("$indent}")
    }

    private fun bridgeCall(model: TypeModel, method: Method): String {
        val payload = payloadExpression(model, method, "Call")
        return "PublicApiBridge.call(" +
            "proxyHandle, \"${escape(model.id)}\", \"${method.name}\", $payload)"
    }

    private fun bridgeCallAsync(model: TypeModel, method: Method): String {
        val payload = payloadExpression(model, method, "Call")
        return "PublicApiBridge.callAsync(" +
            "proxyHandle, \"${escape(model.id)}\", \"${method.name}\", $payload)"
    }

    private fun renderShadow(model: TypeModel): String = """
        |// 由 keel-plugin-ksp 生成，不要手改。
        |package ${model.packageName}
        |
        |/** `${model.fqn}` 的声明方基类影子。 */
        |internal class ${model.simpleName}Shadow : ${model.fqn}()
        |
    """.trimMargin()

    private fun renderDispatcher(model: TypeModel): String = when (model.kind) {
        Kind.PLUGIN -> renderOwnerDispatcher(model)
        Kind.CLASS -> renderShadowDispatcher(model)
        Kind.INTERFACE, Kind.VALUE -> error("接口 / DTO 不生成分发器")
    }

    private fun renderOwnerDispatcher(model: TypeModel): String = buildString {
        appendLine("// 由 keel-plugin-ksp 生成，不要手改。")
        appendLine("package ${model.packageName}")
        appendLine()
        val usesValue = model.methods.any { it.params.isNotEmpty() || it.result !is Wire.Unit }
        val usesArgs = model.methods.any { it.params.size > 1 }
        if (usesArgs) appendLine("import kotlinx.serialization.Serializable")
        if (usesValue) appendLine("import kotlinx.serialization.serializer")
        if (usesSharedList(model.methods)) appendLine("import kotlinx.serialization.builtins.ListSerializer")
        appendLine("import moe.lolosia.keel.api.service.ServiceWire")
        appendLine("import moe.lolosia.keel.api.share.PublicApiDirectory")
        appendLine("import moe.lolosia.keel.api.share.PublicApiDispatcher")
        appendLine("import moe.lolosia.keel.api.share.SharedRef")
        if (usesFlow(model.methods)) {
            appendLine("import moe.lolosia.keel.api.share.SharedStreamRef")
            appendLine("import moe.lolosia.keel.api.share.SharedStreams")
        }
        appendLine()
        model.methods.filter { it.params.size > 1 }.forEach { method ->
            appendLine(renderArgsClass(argsClassName(model, method, "Dispatch"), method))
            appendLine()
        }
        appendLine("/** `${model.fqn}` 的所有者侧分发器。 */")
        val directory = if (model.dispatcherNeedsDirectory) ", private val directory: PublicApiDirectory" else ""
        appendLine("internal class ${model.simpleName}Dispatcher(")
        appendLine("    private val impl: ${model.fqn}$directory,")
        appendLine(") : PublicApiDispatcher {")
        appendLine()
        appendLine("    override val typeId: String = \"${escape(model.id)}\"")
        appendLine()
        appendLine("    override suspend fun dispatch(")
        appendLine("        handle: Long,")
        appendLine("        method: String,")
        appendLine("        payload: ByteArray,")
        appendLine("        callerModule: Long,")
        appendLine("        overrides: Set<String>,")
        appendLine("    ): ByteArray = when (method) {")
        model.methods.forEach { method ->
            appendLine("        \"${method.name}\" -> {")
            append(decodeParams(model, method, "Dispatch", "            "))
            append(ownerCall(method, "            "))
            appendLine("        }")
            appendLine()
        }
        appendLine("        else -> throw IllegalArgumentException(\"${model.simpleName} 没有方法 \$method\")")
        appendLine("    }")
        appendLine("}")
    }

    private fun renderShadowDispatcher(model: TypeModel): String = buildString {
        appendLine("// 由 keel-plugin-ksp 生成，不要手改。")
        appendLine("package ${model.packageName}")
        appendLine()
        val usesValue = model.methods.any { it.params.isNotEmpty() || it.result !is Wire.Unit }
        val usesArgs = model.methods.any { it.params.size > 1 }
        if (usesArgs) appendLine("import kotlinx.serialization.Serializable")
        if (usesValue) appendLine("import kotlinx.serialization.serializer")
        if (usesSharedList(model.methods)) appendLine("import kotlinx.serialization.builtins.ListSerializer")
        appendLine("import moe.lolosia.keel.api.service.ServiceWire")
        appendLine("import moe.lolosia.keel.api.share.PublicApiBridge")
        appendLine("import moe.lolosia.keel.api.share.PublicApiDirectory")
        appendLine("import moe.lolosia.keel.api.share.PublicApiDispatcher")
        appendLine("import moe.lolosia.keel.api.share.SharedRef")
        appendLine("import kotlinx.coroutines.sync.Mutex")
        appendLine("import kotlinx.coroutines.sync.withLock")
        if (usesFlow(model.methods)) {
            appendLine("import moe.lolosia.keel.api.share.SharedStreamRef")
            appendLine("import moe.lolosia.keel.api.share.SharedStreams")
        }
        appendLine()
        model.methods.filter { it.params.size > 1 }.forEach { method ->
            appendLine(renderArgsClass(argsClassName(model, method, "Dispatch"), method))
            appendLine()
        }
        appendLine("/** `${model.fqn}` 的声明方分发器。 */")
        val directory = if (model.dispatcherNeedsDirectory) "private val directory: PublicApiDirectory" else ""
        appendLine("internal class ${model.simpleName}Dispatcher($directory) : PublicApiDispatcher {")
        appendLine()
        appendLine("    override val typeId: String = \"${escape(model.id)}\"")
        appendLine()
        appendLine("    private val shadows = mutableMapOf<Long, ${model.shadowFqn}>()")
        appendLine("    private val shadowLock = Mutex()")
        appendLine()
        appendLine("    override suspend fun dispatch(")
        appendLine("        handle: Long,")
        appendLine("        method: String,")
        appendLine("        payload: ByteArray,")
        appendLine("        callerModule: Long,")
        appendLine("        overrides: Set<String>,")
        appendLine("    ): ByteArray {")
        appendLine("        val shadow = shadowLock.withLock { shadows.getOrPut(handle) { ${model.shadowFqn}() } }")
        appendLine("        return when (method) {")
        model.methods.forEach { method ->
            appendLine("            \"${method.name}\" -> {")
            if (method.open) {
                appendLine("                if (\"${method.name}\" in overrides) {")
                appendLine("                    forward(handle, \"${method.name}\", payload)")
                appendLine("                } else {")
                append(decodeParams(model, method, "Dispatch", "                    "))
                append(localCall(method, "                    "))
                appendLine("                }")
                if (method.result is Wire.Unit) {
                    appendLine("                ByteArray(0)")
                }
            } else {
                append(decodeParams(model, method, "Dispatch", "                "))
                append(localCall(method, "                "))
                if (method.result is Wire.Unit) {
                    appendLine("                ByteArray(0)")
                }
            }
            appendLine("            }")
            appendLine()
            appendLine("            \"base.${method.name}\" -> {")
            append(decodeParams(model, method, "Dispatch", "                "))
            append(localCall(method, "                "))
            if (method.result is Wire.Unit) {
                appendLine("                ByteArray(0)")
            }
            appendLine("            }")
            appendLine()
        }
        appendLine("            else -> throw IllegalArgumentException(\"${model.simpleName} 没有方法 \$method\")")
        appendLine("        }")
        appendLine("    }")
        appendLine()
        appendLine("    private suspend fun forward(handle: Long, method: String, payload: ByteArray): ByteArray =")
        appendLine("        PublicApiBridge.callAsync(handle, typeId, method, payload, owner = true)")
        appendLine("}")
    }

    /** 接口契约的单例提供者分发器：方法与实现类一一对应，走所有者侧。 */
    private fun renderInterfaceDispatcher(model: TypeModel, implFqn: String): String = buildString {
        appendLine("// 由 keel-plugin-ksp 生成，不要手改。")
        appendLine("package ${model.packageName}")
        appendLine()
        val usesValue = model.methods.any { it.params.isNotEmpty() || it.result !is Wire.Unit }
        val usesShared = model.methods.any { method ->
            method.params.any { it.wire is Wire.Shared } || method.result is Wire.Shared
        }
        val usesArgs = model.methods.any { it.params.size > 1 }
        if (usesArgs) appendLine("import kotlinx.serialization.Serializable")
        if (usesValue) appendLine("import kotlinx.serialization.serializer")
        if (usesSharedList(model.methods)) appendLine("import kotlinx.serialization.builtins.ListSerializer")
        appendLine("import moe.lolosia.keel.api.service.ServiceWire")
        if (model.dispatcherNeedsDirectory) {
            appendLine("import moe.lolosia.keel.api.share.PublicApiDirectory")
        }
        appendLine("import moe.lolosia.keel.api.share.PublicApiDispatcher")
        if (usesShared) appendLine("import moe.lolosia.keel.api.share.SharedRef")
        if (usesFlow(model.methods)) {
            appendLine("import moe.lolosia.keel.api.share.SharedStreamRef")
            appendLine("import moe.lolosia.keel.api.share.SharedStreams")
        }
        appendLine()
        model.methods.filter { it.params.size > 1 }.forEach { method ->
            appendLine(renderArgsClass(argsClassName(model, method, "Dispatch"), method))
            appendLine()
        }
        appendLine("/** `${model.fqn}` 的提供者侧分发器；实现类是 `$implFqn`。 */")
        val directory = if (model.dispatcherNeedsDirectory) ", private val directory: PublicApiDirectory" else ""
        appendLine("internal class ${model.simpleName}Dispatcher(private val impl: $implFqn$directory) : PublicApiDispatcher {")
        appendLine()
        appendLine("    override val typeId: String = \"${escape(model.id)}\"")
        appendLine()
        appendLine("    override suspend fun dispatch(")
        appendLine("        handle: Long,")
        appendLine("        method: String,")
        appendLine("        payload: ByteArray,")
        appendLine("        callerModule: Long,")
        appendLine("        overrides: Set<String>,")
        appendLine("    ): ByteArray = when (method) {")
        model.methods.forEach { method ->
            appendLine("        \"${method.name}\" -> {")
            append(decodeParams(model, method, "Dispatch", "            "))
            append(ownerCall(method, "            "))
            appendLine("        }")
            appendLine()
        }
        appendLine("        else -> throw IllegalArgumentException(\"${model.simpleName} 没有方法 \$method\")")
        appendLine("    }")
        appendLine("}")
    }

    private fun argsClassName(model: TypeModel, method: Method, suffix: String): String =
        "${model.simpleName}$suffix${method.name.replaceFirstChar { it.uppercaseChar() }}Args"

    private fun renderArgsClass(name: String, method: Method): String = buildString {
        appendLine("@Serializable")
        appendLine("internal class $name(")
        appendLine(method.params.joinToString(",\n") { "    val ${it.name}: ${it.fqn}" })
        appendLine(")")
    }

    private fun Method.callArguments(): String =
        if (params.size > 1) params.joinToString(", ") { "args.${it.name}" }
        else params.joinToString(", ") { it.name }

    private fun renderSetup(
        mainFqn: String,
        models: List<TypeModel>,
        handlers: List<HandlerEntry>,
        providers: List<SingletonProvider>,
        unionProviders: List<UnionProvider>,
    ): String = buildString {
        val main = models.firstOrNull { it.fqn == mainFqn && it.kind == Kind.PLUGIN }
        val handlerByTarget = handlers.associateBy { it.target }
        val handleTypes = models.filter { !it.isValue }
        // 注入必须在所有单例登记完成之后统一执行，否则先注入的目标查不到后登记的实现
        val injections = mutableListOf<String>()
        val usesPlugin = main != null || handlers.any { it.usesPlugin } ||
            providers.any { it.usePlugin } || unionProviders.any { it.usePlugin }

        appendLine("// 由 keel-plugin-ksp 生成，不要手改。")
        appendLine("package ${mainFqn.substringBeforeLast('.')}")
        appendLine()
        appendLine("import moe.lolosia.keel.api.Plugin")
        appendLine("import moe.lolosia.keel.api.PluginContext")
        appendLine("import moe.lolosia.keel.api.share.GeneratedPublicApi")
        appendLine("import moe.lolosia.keel.api.share.PublicApiKey")
        appendLine("import moe.lolosia.keel.api.share.PublicApiType")
        appendLine()
        appendLine("/** 本插件的 `@PublicApi` 注册入口；由 Worker 在 `onLoad` 之后调用 [setup]。 */")
        appendLine("object KeelPluginPublicApi : GeneratedPublicApi {")
        appendLine()
        appendLine("    override fun setup(plugin: Plugin, context: PluginContext) {")
        if (usesPlugin) {
            appendLine("        val pluginInstance = plugin as $mainFqn")
        }
        if (handleTypes.isNotEmpty()) {
            appendLine("        context.publicApi.declare(")
            appendLine("            types = listOf(")
            handleTypes.forEach { model ->
                appendLine(
                    "                PublicApiType(\"${escape(model.id)}\", hasBase = ${model.hasBase}),"
                )
            }
            appendLine("            ),")
            val entries = handleTypes.mapNotNull { model ->
                when {
                    model.manual -> handlerByTarget[model.fqn]?.expression
                    !model.supported -> null
                    model.kind == Kind.PLUGIN -> generatedDispatcher(model, main = true)
                    model.kind == Kind.CLASS -> generatedDispatcher(model, main = false)
                    else -> null
                }
            }
            if (entries.isNotEmpty()) {
                appendLine("            handlers = listOf(")
                entries.forEach { appendLine("                $it,") }
                appendLine("            ),")
            }
            appendLine("        )")
        }
        if (main != null && main.supported) {
            val dispatcher = if (main.manual) {
                handlerByTarget[main.fqn]?.expression
            } else {
                generatedDispatcher(main, main = true)
            }
            if (dispatcher != null) {
                appendLine("        context.publicApi.register(")
                appendLine("            instance = pluginInstance,")
                appendLine("            key = PublicApiKey<$mainFqn>(\"${escape(main.id)}\"),")
                appendLine("            dispatcher = $dispatcher,")
                appendLine("            singleton = true,")
                appendLine("        )")
                appendLine(
                    "        moe.lolosia.keel.api.di.InjectionRegistry.register(\"${escape(main.fqn)}\", pluginInstance)"
                )
                injections += "pluginInstance"
            }
        }
        providers.forEach { provider ->
            val instance = provider.simpleName.replaceFirstChar { it.lowercaseChar() } + "Instance"
            val injection = when {
                provider.useContext -> "context"
                provider.usePlugin -> "pluginInstance"
                else -> ""
            }
            appendLine("        val $instance = ${provider.implFqn}($injection)")
            provider.contracts.forEach { contract ->
                val args = mutableListOf(instance)
                if (contract.dispatcherNeedsDirectory) args += "context.publicApi"
                appendLine("        context.publicApi.register(")
                appendLine("            instance = $instance,")
                appendLine("            key = PublicApiKey<${contract.fqn}>(\"${escape(contract.id)}\"),")
                appendLine("            dispatcher = ${contract.dispatcherFqn}(${args.joinToString(", ")}),")
                appendLine("            singleton = true,")
                appendLine("        )")
                appendLine(
                    "        moe.lolosia.keel.api.di.InjectionRegistry.register(\"${escape(contract.fqn)}\", $instance)"
                )
            }
            injections += instance
        }
        unionProviders.forEach { provider ->
            val instance = provider.simpleName.replaceFirstChar { it.lowercaseChar() } + "Instance"
            val injection = when {
                provider.useContext -> "context"
                provider.usePlugin -> "pluginInstance"
                else -> ""
            }
            appendLine("        val $instance = ${provider.implFqn}($injection)")
            val primary = provider.contracts.first()
            val extras = provider.contracts.drop(1)
            val packageName = provider.implFqn.substringBeforeLast('.')
            val needsDirectory = provider.contracts
                .flatMap { it.methods }
                .any { method -> method.result is Wire.Shared || method.params.any { it.wire is Wire.Shared } }
            val args = if (needsDirectory) "$instance, context.publicApi" else instance
            appendLine("        context.publicApi.register(")
            appendLine("            instance = $instance,")
            appendLine("            key = PublicApiKey<${primary.fqn}>(\"${escape(primary.id)}\"),")
            appendLine("            dispatcher = $packageName.${provider.simpleName}Dispatcher($args),")
            if (extras.isNotEmpty()) {
                appendLine(
                    "            interfaces = listOf(" +
                        extras.joinToString(", ") { "\"${escape(it.id)}\"" } + "),"
                )
            }
            appendLine("            singleton = ${provider.singleton},")
            appendLine("        )")
            provider.contracts.forEach { contract ->
                appendLine(
                    "        moe.lolosia.keel.api.di.InjectionRegistry.register(\"${escape(contract.fqn)}\", $instance)"
                )
            }
            injections += instance
        }
        injections.forEach { appendLine("        KeelPluginInjector.inject($it, context)") }
        appendLine("    }")
        appendLine()
        appendLine("    override fun release(plugin: Plugin) {}")
        appendLine("}")
    }

    private fun generatedDispatcher(model: TypeModel, main: Boolean): String {
        val args = mutableListOf<String>()
        if (main || model.kind == Kind.PLUGIN) args += "pluginInstance"
        if (model.dispatcherNeedsDirectory) args += "context.publicApi"
        return "${model.dispatcherFqn}(${args.joinToString(", ")})"
    }

    // ---------------------------------- 方法体片段 ----------------------------------

    private fun decodeParams(
        model: TypeModel,
        method: Method,
        argsSuffix: String,
        indent: String,
    ): String = buildString {
        if (method.params.size > 1) {
            val argsName = argsClassName(model, method, argsSuffix)
            appendLine(
                "${indent}val args = ServiceWire.decode(serializer<$argsName>(), payload)"
            )
            return@buildString
        }
        method.params.firstOrNull()?.let { param ->
            when (val wire = param.wire) {
                is Wire.Shared -> append(decodeSharedParam(wire, param.name, indent))
                else ->
                    appendLine(
                        "${indent}val ${param.name} = " +
                            "ServiceWire.decode(${serializer(wire)}, payload)"
                    )
            }
        }
    }

    private fun ownerCall(method: Method, indent: String): String = buildString {
        val call = "impl.${method.name}(${method.callArguments()})"
        when (val result = method.result) {
            Wire.Unit -> {
                appendLine("${indent}$call")
                appendLine("${indent}ByteArray(0)")
            }
            is Wire.Shared -> append(encodeSharedResult(result, call, indent))
            is Wire.Flow -> append(encodeFlowResult(result, call, indent))
            else -> appendLine("${indent}ServiceWire.encode(${serializer(result)}, $call)")
        }
    }

    private fun localCall(method: Method, indent: String): String = buildString {
        val call = "shadow.${method.name}(${method.callArguments()})"
        when (val result = method.result) {
            Wire.Unit -> appendLine("${indent}$call")
            is Wire.Shared -> append(encodeSharedResult(result, call, indent))
            is Wire.Flow -> append(encodeFlowResult(result, call, indent))
            else -> appendLine("${indent}ServiceWire.encode(${serializer(result)}, $call)")
        }
    }

    /** 所有者侧：把 Flow 登记成会话，把引用编码回调用方。 */
    private fun encodeFlowResult(
        result: Wire.Flow,
        call: String,
        indent: String,
    ): String = buildString {
        appendLine("${indent}val value = $call")
        if (result.raw) {
            appendLine("${indent}val ref = SharedStreams.openRaw(handle, value)")
        } else {
            appendLine(
                "${indent}val ref = SharedStreams.open(handle, value, ${serializer(result.element)})"
            )
        }
        appendLine("${indent}ServiceWire.encode(SharedStreamRef.serializer(), ref)")
    }

    private fun signature(params: List<Param>): String =
        params.joinToString(", ") { "${it.name}: ${it.fqn}" }

    private fun serializer(wire: Wire): String = when (wire) {
        Wire.Unit -> error("Unit 没有序列化器")
        is Wire.Flow -> error("Flow 不能直接序列化")
        is Wire.Value -> "serializer<${wire.type}>()"
        is Wire.Shared -> "SharedRef.serializer()"
    }

    private fun usesFlow(methods: List<Method>): Boolean =
        methods.any { it.result is Wire.Flow }

    private fun usesGenericFlow(methods: List<Method>): Boolean =
        methods.any { (it.result as? Wire.Flow)?.raw == false }

    /** `ByteArray` 在按值类型里渲染成 `ByteArray`（或带包名的文本）；流里走原始字节分支。 */
    private fun Wire.isByteArray(): Boolean =
        this is Wire.Value && (type == "ByteArray" || type == "kotlin.ByteArray")

    /** 共享对象的代理类名；与 impl 侧 `renderProxy` 的命名保持一致。 */
    private fun sharedProxy(fqn: String, simple: String): String =
        "${fqn.substringBeforeLast('.')}.$simple" + "Proxy"

    /** 模型里是否有共享对象列表；决定生成文件要不要导入 `ListSerializer`。 */
    private fun usesSharedList(methods: List<Method>): Boolean =
        methods.any { method ->
            method.params.any { (it.wire as? Wire.Shared)?.list == true } ||
                (method.result as? Wire.Shared)?.list == true
        }

    /** 代理侧：把共享结果解码成本地代理；[extra] 是代理构造器额外参数（如 `, directory`）。 */
    private fun decodeSharedResult(
        result: Wire.Shared,
        call: String,
        indent: String,
        extra: String,
    ): String = buildString {
        when {
            result.list -> {
                appendLine(
                    "${indent}val refs = ServiceWire.decode(" +
                        "ListSerializer(SharedRef.serializer()), $call)"
                )
                appendLine("${indent}return refs.map { ${result.proxy}(it.handle$extra) }")
            }
            result.nullable -> {
                appendLine("${indent}val ref = ServiceWire.decode(SharedRef.serializer(), $call)")
                appendLine(
                    "${indent}return if (ref.handle == 0L) null else " +
                        "${result.proxy}(ref.handle$extra)"
                )
            }
            else -> {
                appendLine("${indent}val ref = ServiceWire.decode(SharedRef.serializer(), $call)")
                appendLine("${indent}return ${result.proxy}(ref.handle$extra)")
            }
        }
    }

    /** 所有者侧：把本地调用结果编码成共享句柄载荷。 */
    private fun encodeSharedResult(
        result: Wire.Shared,
        call: String,
        indent: String,
    ): String = buildString {
        appendLine("${indent}val value = $call")
        when {
            result.list -> appendLine(
                "${indent}ServiceWire.encode(ListSerializer(SharedRef.serializer()), " +
                    "value.mapNotNull { directory.handleOfOrNull(it)?.let { h -> SharedRef(h) } })"
            )
            result.nullable -> appendLine(
                "${indent}ServiceWire.encode(SharedRef.serializer(), " +
                    "SharedRef(value?.let { directory.handleOfOrNull(it) } ?: 0))"
            )
            else -> appendLine(
                "${indent}ServiceWire.encode(SharedRef.serializer(), " +
                    "SharedRef(directory.handleOf(value)))"
            )
        }
    }

    /** 代理侧：把共享参数编码成句柄载荷表达式。 */
    private fun encodeSharedParam(wire: Wire.Shared, name: String): String = when {
        wire.list ->
            "ServiceWire.encode(ListSerializer(SharedRef.serializer()), " +
                "$name.map { SharedRef(directory.handleOf(it)) })"
        wire.nullable ->
            "ServiceWire.encode(SharedRef.serializer(), " +
                "$name?.let { SharedRef(directory.handleOf(it)) } ?: SharedRef(0))"
        else -> "ServiceWire.encode(SharedRef.serializer(), SharedRef(directory.handleOf($name)))"
    }

    /** 所有者侧：把共享参数载荷解码成代理。 */
    private fun decodeSharedParam(
        wire: Wire.Shared,
        name: String,
        indent: String,
    ): String = buildString {
        val extra = if (directoryNeeds[wire.fqn] == true) ", directory" else ""
        when {
            wire.list -> appendLine(
                "${indent}val $name = ServiceWire.decode(" +
                    "ListSerializer(SharedRef.serializer()), payload)" +
                    ".map { ${wire.proxy}(it.handle$extra) }"
            )
            wire.nullable -> {
                appendLine("${indent}val ${name}Ref = ServiceWire.decode(SharedRef.serializer(), payload)")
                appendLine(
                    "${indent}val $name = if (${name}Ref.handle == 0L) null else " +
                        "${wire.proxy}(${name}Ref.handle$extra)"
                )
            }
            else -> appendLine(
                "${indent}val $name = ${wire.proxy}(" +
                    "ServiceWire.decode(SharedRef.serializer(), payload).handle$extra)"
            )
        }
    }

    // ---------------------------------- 注解与文件 ----------------------------------

    private fun idOf(type: KSClassDeclaration): String? {
        val annotation = type.annotations.firstOrNull { it.isNamed(PUBLIC_API) } ?: return null
        val id = annotation.arguments.firstOrNull()?.value as? String
        return id?.takeIf { it.isNotBlank() }
    }

    private fun handlerTarget(handler: KSClassDeclaration): String? {
        val annotation = handler.annotations.firstOrNull { it.isNamed(PUBLIC_API_HANDLER) } ?: return null
        val type = annotation.arguments.firstOrNull()?.value as? KSType ?: return null
        return type.declaration.qualifiedName?.asString()
    }

    private fun handlerInstantiation(
        handler: KSClassDeclaration,
        mainName: String,
        mainType: KSType,
    ): Instantiation? {
        val name = handler.qualifiedName?.asString() ?: return null
        if (handler.classKind == ClassKind.OBJECT) return Instantiation(name, usesPlugin = false)

        val parameters = handler.primaryConstructor?.parameters.orEmpty()
        return when {
            parameters.isEmpty() -> Instantiation("$name()", usesPlugin = false)

            parameters.size == 1 -> {
                val parameterType = parameters.first().type.resolve()
                val parameterName = parameterType.declaration.qualifiedName?.asString()
                when {
                    parameterName == PLUGIN_CONTEXT ->
                        Instantiation("$name(context)", usesPlugin = false)

                    runCatching { parameterType.isAssignableFrom(mainType) }.getOrDefault(false) ->
                        Instantiation("$name(pluginInstance)", usesPlugin = true)

                    else -> null
                }
            }

            else -> null
        }
    }

    private fun KSAnnotation.isNamed(name: String): Boolean =
        annotationType.resolve().declaration.qualifiedName?.asString() == name

    private fun KSType.render(): String {
        val name = declaration.qualifiedName?.asString() ?: declaration.simpleName.asString()
        val base = when (name) {
            "kotlin.Unit" -> "Unit"
            "kotlin.String" -> "String"
            "kotlin.Int" -> "Int"
            "kotlin.Long" -> "Long"
            "kotlin.Short" -> "Short"
            "kotlin.Byte" -> "Byte"
            "kotlin.Boolean" -> "Boolean"
            "kotlin.Float" -> "Float"
            "kotlin.Double" -> "Double"
            "kotlin.ByteArray" -> "ByteArray"
            else -> name
        }
        val text = if (arguments.isEmpty()) base else
            base + "<" + arguments.joinToString(", ") { it.type?.resolve()?.render() ?: "*" } + ">"
        return if (isMarkedNullable) "$text?" else text
    }

    /** DTO / 枚举：按值传，需要在 api 里镜像。 */
    private fun isValueDeclaration(declaration: KSClassDeclaration): Boolean =
        declaration.classKind == ClassKind.ENUM_CLASS ||
            (declaration.classKind == ClassKind.CLASS && Modifier.DATA in declaration.modifiers)

    private fun isSerializable(declaration: KSClassDeclaration): Boolean =
        declaration.annotations.any { it.isNamed(SERIALIZABLE) } ||
            declaration.annotations.any { it.isNamed(SERIALIZABLE_WITH) }

    /**
     * 收集 `@Inject` 属性，按目标类分组。
     *
     * 只接受 `@PublicApi` 接口契约：声明方已经生成了 `PluginContext.<name>` 访问器，
     * 注入时直接复用，不另建一张类型表。
     */
    private fun collectInjectTargets(
        resolver: Resolver,
        localContracts: Set<String>,
    ): List<InjectTarget> {
        val grouped = LinkedHashMap<KSClassDeclaration, MutableList<InjectProperty>>()
        val accessorPackages = mutableMapOf<String, String>()

        resolver.getSymbolsWithAnnotation(INJECT)
            .filterIsInstance<KSPropertyDeclaration>()
            .forEach { property ->
                val owner = property.parentDeclaration as? KSClassDeclaration
                if (owner == null || owner.classKind != ClassKind.CLASS) {
                    logger.warn("@Inject 只能标在普通类的属性上：${property.simpleName.asString()}", property)
                    return@forEach
                }
                if (!property.isMutable) {
                    logger.error("@Inject 属性必须是 var：${owner.simpleName.asString()}.${property.simpleName.asString()}", property)
                    return@forEach
                }
                if (property.visibility() == Visibility.PRIVATE || property.visibility() == Visibility.PROTECTED) {
                    logger.error(
                        "@Inject 属性不能是 private / protected：${owner.simpleName.asString()}.${property.simpleName.asString()}",
                        property,
                    )
                    return@forEach
                }
                val type = property.type.resolve()
                if (type.arguments.isNotEmpty()) {
                    logger.warn("@Inject 不支持泛型类型，已跳过：${property.simpleName.asString()}", property)
                    return@forEach
                }
                val contract = type.declaration as? KSClassDeclaration
                if (contract == null ||
                    contract.classKind != ClassKind.INTERFACE ||
                    contract.annotations.none { it.isNamed(PUBLIC_API) } ||
                    isSerializable(contract)
                ) {
                    logger.warn(
                        "@Inject 的类型必须是 @PublicApi 接口契约，已跳过：" +
                            "${owner.simpleName.asString()}.${property.simpleName.asString()}",
                        property,
                    )
                    return@forEach
                }
                val accessor = contract.simpleName.asString().replaceFirstChar { it.lowercaseChar() }
                val accessorPackage = contract.packageName.asString()
                val typeFqn = contract.qualifiedName?.asString() ?: return@forEach
                val local = typeFqn in localContracts
                val previous = accessorPackages.putIfAbsent(accessor, accessorPackage)
                if (previous != null && previous != accessorPackage) {
                    logger.warn(
                        "@Inject 访问器名冲突：$accessor（$previous / $accessorPackage），已跳过",
                        property,
                    )
                    return@forEach
                }
                grouped.getOrPut(owner) { mutableListOf() } += InjectProperty(
                    name = property.simpleName.asString(),
                    typeFqn = typeFqn,
                    nullable = type.isMarkedNullable,
                    local = local,
                    accessor = accessor,
                    accessorPackage = accessorPackage,
                )
            }

        return grouped.mapNotNull { (owner, properties) ->
            val fqn = owner.qualifiedName?.asString() ?: return@mapNotNull null
            InjectTarget(fqn, properties)
        }
    }

    /** 生成 `KeelPluginInjector`；没有 `@Inject` 时也生成空实现，Worker 可无条件引用。 */
    private fun emitInjector(mainFqn: String, targets: List<InjectTarget>) {
        val packageName = mainFqn.substringBeforeLast('.')
        val accessors = targets
            .flatMap { it.properties }
            .filterNot { it.local }
            .associate { it.accessor to it.accessorPackage }
        val code = buildString {
            appendLine(API_HEADER)
            appendLine("package $packageName")
            appendLine()
            appendLine("import moe.lolosia.keel.api.PluginContext")
            appendLine("import moe.lolosia.keel.api.share.GeneratedInjector")
            accessors.forEach { (name, pkg) ->
                if (pkg != packageName) appendLine("import $pkg.$name")
            }
            appendLine()
            appendLine("/** 本插件的 `@Inject` 注入器；每次进入运行时先 reset，再按目标注入。 */")
            appendLine("object KeelPluginInjector : GeneratedInjector {")
            appendLine()
            appendLine("    private val targets = mutableListOf<Any>()")
            appendLine()
            appendLine("    override fun reset() {")
            appendLine("        targets.clear()")
            appendLine("        moe.lolosia.keel.api.di.InjectionRegistry.clear()")
            appendLine("    }")
            appendLine()
            appendLine("    override fun inject(target: Any, context: PluginContext) {")
            if (targets.isEmpty()) {
                appendLine("        // 没有 @Inject 目标")
            } else {
                appendLine("        when (target) {")
                targets.forEachIndexed { index, target ->
                    appendLine("            is ${target.fqn} -> injectTarget$index(target, context)")
                }
                appendLine("        }")
            }
            appendLine("        if (targets.none { it === target }) targets += target")
            appendLine("    }")
            appendLine()
            appendLine("    override fun refresh(context: PluginContext) {")
            appendLine("        for (target in targets.toList()) inject(target, context)")
            appendLine("    }")
            targets.forEachIndexed { index, target ->
                appendLine()
                appendLine("    private fun injectTarget$index(target: ${target.fqn}, context: PluginContext) {")
                target.properties.forEach { property ->
                    val value = when {
                        property.local && property.nullable ->
                            "moe.lolosia.keel.api.di.InjectionRegistry.get<${property.typeFqn}>(\"${property.typeFqn}\")"

                        property.local ->
                            "moe.lolosia.keel.api.di.InjectionRegistry.require<${property.typeFqn}>(\"${property.typeFqn}\")"

                        property.nullable -> "context.${property.accessor}OrNull"
                        else -> "context.${property.accessor}"
                    }
                    appendLine("        target.${property.name} = $value")
                }
                appendLine("    }")
            }
            appendLine("}")
        }
        writeFile("KeelPluginInjector", packageName, code, emptyArray())
    }


    private fun writeFile(
        fileName: String,
        packageName: String,
        code: String,
        dependencies: Array<KSFile>,
    ) {
        val file = codeGenerator.createNewFile(
            dependencies = Dependencies(false, *dependencies),
            packageName = packageName,
            fileName = fileName,
            extensionName = "kt",
        )
        file.bufferedWriter().use { it.write(code) }
    }

    private fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    private companion object {
        const val PUBLIC_API = "moe.lolosia.keel.api.annotation.PublicApi"
        const val PUBLIC_API_HANDLER = "moe.lolosia.keel.api.annotation.PublicApiHandler"
        const val PUBLIC_API_PROVIDER = "moe.lolosia.keel.api.annotation.PublicApiProvider"
        const val LOCAL_MEMBER = "moe.lolosia.keel.api.annotation.LocalMember"
        const val SINGLETON = "moe.lolosia.keel.api.annotation.Singleton"
        const val INJECT = "moe.lolosia.keel.api.annotation.Inject"
        const val PLUGIN_CONTEXT = "moe.lolosia.keel.api.PluginContext"
        const val SERIALIZABLE = "kotlinx.serialization.Serializable"
        const val SERIALIZABLE_WITH = "kotlinx.serialization.SerializableWith"
        const val UNIT = "kotlin.Unit"
        const val LIST = "kotlin.collections.List"
        const val FLOW = "kotlinx.coroutines.flow.Flow"
        const val API_HEADER = "// 由 keel-plugin-ksp 生成，不要手改。"
        val COLLECTIONS = setOf(
            "kotlin.collections.List",
            "kotlin.collections.Set",
            "kotlin.collections.Map",
        )
        val PRIMITIVES = setOf(
            "kotlin.String",
            "kotlin.Boolean",
            "kotlin.Int",
            "kotlin.Long",
            "kotlin.Short",
            "kotlin.Byte",
            "kotlin.Float",
            "kotlin.Double",
            "kotlin.ByteArray",
            "kotlin.UInt",
            "kotlin.ULong",
            "kotlin.UShort",
            "kotlin.UByte",
        )
        val ANY_METHODS = setOf("equals", "hashCode", "toString")
    }
}
