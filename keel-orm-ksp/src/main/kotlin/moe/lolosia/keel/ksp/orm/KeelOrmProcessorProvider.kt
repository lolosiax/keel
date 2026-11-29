package moe.lolosia.keel.ksp.orm

import com.google.devtools.ksp.getVisibility
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.Visibility
import com.google.devtools.ksp.validate

private const val TABLE_ANNOTATION = "moe.lolosia.keel.orm.annotation.Table"
private const val ID_ANNOTATION = "moe.lolosia.keel.orm.annotation.Id"
private const val GENERATED_ANNOTATION = "moe.lolosia.keel.orm.annotation.Generated"
private const val COLUMN_ANNOTATION = "moe.lolosia.keel.orm.annotation.Column"
private const val TRANSIENT_ANNOTATION = "moe.lolosia.keel.orm.annotation.Transient"
private const val WHEN_CREATED_ANNOTATION = "moe.lolosia.keel.orm.annotation.WhenCreated"
private const val WHEN_MODIFIED_ANNOTATION = "moe.lolosia.keel.orm.annotation.WhenModified"
private const val VERSION_ANNOTATION = "moe.lolosia.keel.orm.annotation.Version"
private const val SOFT_DELETE_ANNOTATION = "moe.lolosia.keel.orm.annotation.SoftDelete"
private const val ONE_TO_MANY_ANNOTATION = "moe.lolosia.keel.orm.annotation.OneToMany"
private const val MANY_TO_ONE_ANNOTATION = "moe.lolosia.keel.orm.annotation.ManyToOne"
private const val ONE_TO_ONE_ANNOTATION = "moe.lolosia.keel.orm.annotation.OneToOne"

/** 引导安装器的固定落点；`keel-plugin-ksp` 生成的 Worker 入口按这个 FQN 调用。 */
private const val BOOTSTRAP_PACKAGE = "moe.lolosia.keel.orm.generated"

/** 构建期方言；由 `moe.lolosia.keel.database` 通过 `ksp { arg(...) }` 传入。 */
private const val DIALECT_OPTION = "keel.orm.dialect"

/**
 * 生成物落点；存在时直接写进该目录，而不是 KSP 输出目录。
 *
 * `moe.lolosia.keel.database` 会把它设成 `build/generated/keel/orm` 并挂进
 * `nativeMain` 源码集：KSP2 不处理 commonMain / intermediate 源集，而 `nativeMain`
 * 参与 metadata 编译，所以生成物必须落在能被共享源集直接看到、又不在 `src/` 里的目录。
 */
private const val ORM_DIR_OPTION = "keel.orm.dir"

/** 生成物首行；写进普通目录时用它区分「生成文件」与用户手写文件。 */
private const val HEADER = "// 由 keel-orm-ksp 生成，不要手改。"

/**
 * 实体生成器：`@Table` → `<Entity>Meta`、`<Entity>Columns`、`OrmMetaBootstrap`。
 *
 * 生成的列扩展落在实体所在包，查询代码与实体同包时不需要额外 import。
 * 引导安装器是聚合产物（`aggregating = true`），每个编译目标各生成一份。
 */
class KeelOrmProcessorProvider : SymbolProcessorProvider {

    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        KeelOrmProcessor(
            codeGenerator = environment.codeGenerator,
            logger = environment.logger,
            options = environment.options,
        )
}

private class KeelOrmProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
    private val options: Map<String, String>,
) : SymbolProcessor {

    private var generated = false

    private val outputDir: java.io.File? =
        options[ORM_DIR_OPTION]?.takeIf { it.isNotBlank() }?.let { java.io.File(it) }

    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (generated) return emptyList()

        val dialect = resolveDialect() ?: return emptyList()

        val symbols = resolver.getSymbolsWithAnnotation(TABLE_ANNOTATION)
            .filterIsInstance<KSClassDeclaration>()
            .toList()

        // 还没解析完的符号留到下一轮，避免误报「实体缺列 / 缺 @Id」
        val pending = symbols.filterNot { it.validate() }
        if (pending.isNotEmpty()) return pending

        val entities = symbols.mapNotNull { parse(it) }
        resolveAssociations(entities)
        entities.forEach { generateEntity(it) }
        generateBootstrap(entities, dialect)
        generated = true
        return emptyList()
    }

    private fun resolveDialect(): String? {
        val raw = options[DIALECT_OPTION]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "sqlite"
        return when (raw) {
            "sqlite" -> "SqliteDialect"
            "mariadb", "mysql" -> "MariaDbDialect"
            else -> {
                logger.error("未知的 keel.orm.dialect=$raw；只支持 sqlite / mariadb")
                null
            }
        }
    }

    private class FieldModel(
        val property: String,
        val column: String,
        val kotlinType: String,
        val ormType: String,
        val nullable: Boolean,
        val id: Boolean,
        val generated: Boolean,
        val created: Boolean,
        val modified: Boolean,
        val version: Boolean,
        val softDelete: Boolean,
    )

    private class EntityModel(
        val declaration: KSClassDeclaration,
        val pkg: String,
        val simpleName: String,
        val table: String,
        val fields: List<FieldModel>,
        val rawToMany: List<RawToMany>,
        val rawToOne: List<RawToOne>,
    ) {
        val toMany = mutableListOf<ResolvedToMany>()
        val toOne = mutableListOf<ResolvedToOne>()
    }

    private class RawToMany(
        val property: String,
        val target: KSClassDeclaration,
        val mappedBy: String,
        val cascade: Set<String>,
        val orphanRemoval: Boolean,
    )

    private class RawToOne(
        val property: String,
        val target: KSClassDeclaration,
        val fk: String,
        val cascade: Set<String>,
    )

    private class ResolvedToMany(
        val raw: RawToMany,
        val target: EntityModel,
        val mappedByField: FieldModel,
    )

    private class ResolvedToOne(
        val raw: RawToOne,
        val target: EntityModel,
        val fkField: FieldModel,
    )

    private fun parse(declaration: KSClassDeclaration): EntityModel? {
        if (declaration.classKind != ClassKind.CLASS) {
            logger.error("@Table 只能标在普通 class 上", declaration)
            return null
        }
        if (declaration.getVisibility() != Visibility.PUBLIC) {
            logger.error("实体类必须是 public（去掉 private / internal）", declaration)
            return null
        }
        val table = declaration.stringArgument(TABLE_ANNOTATION)
        if (table.isNullOrBlank()) {
            logger.error("@Table 需要显式表名", declaration)
            return null
        }

        val fields = mutableListOf<FieldModel>()
        val rawToMany = mutableListOf<RawToMany>()
        val rawToOne = mutableListOf<RawToOne>()
        var id: FieldModel? = null

        for (owner in hierarchy(declaration)) {
            for (property in owner.declarations.filterIsInstance<KSPropertyDeclaration>()) {
                if (property.hasAnnotation(TRANSIENT_ANNOTATION)) continue
                if (property.getVisibility() == Visibility.PRIVATE) {
                    logger.error("实体列属性不能是 private：${property.simpleName.asString()}", property)
                    continue
                }
                if (!property.isMutable) {
                    logger.error("实体列属性必须是 var：${property.simpleName.asString()}", property)
                    continue
                }

                val oneToMany = property.annotation(ONE_TO_MANY_ANNOTATION)
                val manyToOne = property.annotation(MANY_TO_ONE_ANNOTATION)
                val oneToOne = property.annotation(ONE_TO_ONE_ANNOTATION)
                if (oneToMany != null || manyToOne != null || oneToOne != null) {
                    val target = associationTarget(property, oneToMany != null)
                    if (target == null) {
                        logger.error("关联属性类型不受支持：${property.simpleName.asString()}", property)
                        continue
                    }
                    if (oneToMany != null) {
                        rawToMany += RawToMany(
                            property = property.simpleName.asString(),
                            target = target,
                            mappedBy = oneToMany.stringArg("mappedBy").orEmpty(),
                            cascade = oneToMany.enumSetArg("cascade"),
                            orphanRemoval = oneToMany.boolArg("orphanRemoval"),
                        )
                    } else {
                        val annotation = manyToOne ?: oneToOne!!
                        rawToOne += RawToOne(
                            property = property.simpleName.asString(),
                            target = target,
                            fk = annotation.stringArg("fk").orEmpty(),
                            cascade = annotation.enumSetArg("cascade"),
                        )
                    }
                    continue
                }

                val resolved = property.type.resolve()
                val mapping = typeMapping(resolved)
                if (mapping == null) {
                    logger.error(
                        "无法映射的属性类型：${resolved.declaration.simpleName.asString()}" +
                            "（${property.simpleName.asString()}）",
                        property,
                    )
                    continue
                }

                val isId = property.hasAnnotation(ID_ANNOTATION)
                val created = property.hasAnnotation(WHEN_CREATED_ANNOTATION)
                val modified = property.hasAnnotation(WHEN_MODIFIED_ANNOTATION)
                val version = property.hasAnnotation(VERSION_ANNOTATION)
                val softDelete = property.hasAnnotation(SOFT_DELETE_ANNOTATION)
                val qualified = resolved.declaration.qualifiedName?.asString()
                if ((created || modified || softDelete) && qualified != "kotlin.time.Instant") {
                    logger.error(
                        "@WhenCreated / @WhenModified / @SoftDelete 只能标在 Instant 属性上：" +
                            property.simpleName.asString(),
                        property,
                    )
                    continue
                }
                if (version && qualified != "kotlin.Long" && qualified != "kotlin.Int") {
                    logger.error("@Version 只能标在 Long / Int 属性上：${property.simpleName.asString()}", property)
                    continue
                }
                if (softDelete && !resolved.isMarkedNullable) {
                    logger.error("@SoftDelete 属性必须可空（Instant?）", property)
                    continue
                }
                val field = FieldModel(
                    property = property.simpleName.asString(),
                    column = property.columnName() ?: snakeCase(property.simpleName.asString()),
                    kotlinType = mapping.first,
                    ormType = mapping.second,
                    nullable = resolved.isMarkedNullable,
                    id = isId,
                    generated = isId && property.hasAnnotation(GENERATED_ANNOTATION),
                    created = created,
                    modified = modified,
                    version = version,
                    softDelete = softDelete,
                )
                if (isId) {
                    if (id != null) {
                        logger.error("实体只能有一个 @Id", property)
                        return null
                    }
                    if (field.nullable) {
                        logger.error("@Id 不能是可空类型", property)
                        return null
                    }
                    id = field
                }
                fields += field
            }
        }

        if (id == null) {
            logger.error("实体缺少 @Id：${declaration.simpleName.asString()}", declaration)
            return null
        }
        if (fields.isEmpty()) {
            logger.error("实体没有可映射的列：${declaration.simpleName.asString()}", declaration)
            return null
        }

        return EntityModel(
            declaration = declaration,
            pkg = declaration.packageName.asString(),
            simpleName = declaration.simpleName.asString(),
            table = table,
            fields = fields,
            rawToMany = rawToMany,
            rawToOne = rawToOne,
        )
    }

    /** 关联属性类型：to-many 取 `MutableList<X>` 的 X，to-one 直接取属性类型。 */
    private fun associationTarget(property: KSPropertyDeclaration, toMany: Boolean): KSClassDeclaration? {
        val type = property.type.resolve()
        val declaration = if (toMany) {
            val argument = type.arguments.firstOrNull()?.type?.resolve() ?: return null
            argument.declaration as? KSClassDeclaration
        } else {
            type.declaration as? KSClassDeclaration
        }
        if (declaration == null || declaration.classKind != ClassKind.CLASS) return null
        return declaration
    }

    private fun resolveAssociations(entities: List<EntityModel>) {
        val byQualified = entities.associateBy { it.declaration.qualifiedName?.asString() }
        entities.forEach { entity ->
            entity.rawToMany.forEach { raw ->
                val target = byQualified[raw.target.qualifiedName?.asString()]
                if (target == null) {
                    logger.error(
                        "@OneToMany 目标未在本次编译中声明 @Table：${raw.target.qualifiedName?.asString()}",
                        entity.declaration,
                    )
                    return@forEach
                }
                val fk = target.fields.firstOrNull { it.property == raw.mappedBy }
                if (fk == null) {
                    logger.error(
                        "@OneToMany(mappedBy=\"${raw.mappedBy}\") 在 ${target.simpleName} 里找不到对应列",
                        entity.declaration,
                    )
                    return@forEach
                }
                entity.toMany += ResolvedToMany(raw, target, fk)
            }
            entity.rawToOne.forEach { raw ->
                val target = byQualified[raw.target.qualifiedName?.asString()]
                if (target == null) {
                    logger.error(
                        "关联目标未在本次编译中声明 @Table：${raw.target.qualifiedName?.asString()}",
                        entity.declaration,
                    )
                    return@forEach
                }
                val fk = entity.fields.firstOrNull { it.property == raw.fk }
                if (fk == null) {
                    logger.error("关联 fk=\"${raw.fk}\" 不是已映射的列", entity.declaration)
                    return@forEach
                }
                entity.toOne += ResolvedToOne(raw, target, fk)
            }
        }
    }

    /** 沿 superclass 链收集字段；基类在前，`Any` 停止。 */
    private fun hierarchy(declaration: KSClassDeclaration): List<KSClassDeclaration> {
        val chain = mutableListOf<KSClassDeclaration>()
        var current: KSClassDeclaration? = declaration
        while (current != null) {
            val qualified = current.qualifiedName?.asString()
            if (qualified == null || qualified == "kotlin.Any") break
            chain += current
            current = current.superTypes
                .mapNotNull { it.resolve().declaration as? KSClassDeclaration }
                .firstOrNull { it.classKind == ClassKind.CLASS }
        }
        return chain.reversed()
    }

    /** Kotlin 类型 → (列扩展的类型名, `OrmTypes` 表达式)；不支持时返回 null。 */
    private fun typeMapping(type: KSType): Pair<String, String>? {
        val qualified = type.declaration.qualifiedName?.asString() ?: return null
        return when (qualified) {
            "kotlin.String" -> "String" to "OrmTypes.TEXT"
            "kotlin.Int" -> "Int" to "OrmTypes.INT32"
            "kotlin.Long" -> "Long" to "OrmTypes.INT"
            "kotlin.Double" -> "Double" to "OrmTypes.REAL"
            "kotlin.Boolean" -> "Boolean" to "OrmTypes.BOOL"
            "kotlin.ByteArray" -> "ByteArray" to "OrmTypes.BLOB"
            "kotlin.time.Instant" -> "kotlin.time.Instant" to "OrmTypes.INSTANT"
            "moe.lolosia.keel.orm.Decimal" -> "moe.lolosia.keel.orm.Decimal" to "OrmTypes.DECIMAL"
            "kotlinx.serialization.json.JsonElement" ->
                "kotlinx.serialization.json.JsonElement" to "OrmTypes.JSON"

            else -> {
                val declaration = type.declaration as? KSClassDeclaration ?: return null
                if (declaration.classKind != ClassKind.ENUM_CLASS) return null
                qualified to "OrmTypes.enum<$qualified>()"
            }
        }
    }

    private fun generateEntity(entity: EntityModel) {
        val containing = entity.declaration.containingFile
        writeFile(entity.pkg, "${entity.simpleName}Meta", metaText(entity), containing)
        writeFile(entity.pkg, "${entity.simpleName}Columns", columnsText(entity), containing)
    }

    private fun writeFile(pkg: String, name: String, text: String, containing: KSFile?) {
        write(pkg, name, text, listOfNotNull(containing), aggregating = false)
    }

    private fun write(
        pkg: String,
        name: String,
        text: String,
        sources: List<KSFile>,
        aggregating: Boolean,
    ) {
        val dir = outputDir
        if (dir != null) {
            writeSourceFile(dir, pkg, name, text)
            return
        }
        val file = codeGenerator.createNewFile(
            dependencies = Dependencies(aggregating, *sources.toTypedArray()),
            packageName = pkg,
            fileName = name,
        )
        file.write(text.encodeToByteArray())
    }

    /**
     * 直接写进 Gradle 指定的生成目录（默认 `build/generated/keel/orm`）。
     *
     * 已存在但不是生成物时不动它，避免覆盖用户手写的同名文件。
     */
    private fun writeSourceFile(root: java.io.File, pkg: String, name: String, text: String) {
        val dir = java.io.File(root, pkg.replace('.', '/'))
        dir.mkdirs()
        val file = java.io.File(dir, "$name.kt")
        if (file.isFile && !file.readText().startsWith(HEADER)) {
            logger.warn("ORM 生成物已存在且不是生成文件，跳过：${file.path}")
            return
        }
        // 多个 KSP 任务 / 并行构建可能同时写同一份生成物；用进程间文件锁串行化
        val lock = java.io.File(
            System.getProperty("java.io.tmpdir"),
            "keel-orm-${root.absolutePath.hashCode()}.lock",
        )
        java.nio.channels.FileChannel.open(
            lock.toPath(),
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.WRITE,
        ).use { channel ->
            channel.lock().use {
                // 清理上一次被中断留下的临时文件
                dir.listFiles { entry ->
                    entry.isFile && entry.name.startsWith("$name") && entry.name.endsWith(".tmp")
                }?.forEach { it.delete() }
                val tmp = java.io.File.createTempFile(name, ".tmp", dir)
                tmp.writeText(text)
                java.nio.file.Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
    }

    private fun metaText(entity: EntityModel): String {
        val id = entity.fields.first { it.id }
        val insert = entity.fields.filterNot { it.id && it.generated }
        val update = entity.fields.filterNot { it.id }

        val created = entity.fields.firstOrNull { it.created }
        val modified = entity.fields.firstOrNull { it.modified }
        val version = entity.fields.firstOrNull { it.version }
        val softDelete = entity.fields.firstOrNull { it.softDelete }

        val extras = buildString {
            fun line(text: String) = append(text).append('\n')

            created?.let { line("    override val createdColumn: String? = \"${it.column}\"") }
            modified?.let { line("    override val modifiedColumn: String? = \"${it.column}\"") }
            version?.let { line("    override val versionColumn: String? = \"${it.column}\"") }
            softDelete?.let { line("    override val softDeleteColumn: String? = \"${it.column}\"") }
            if (created != null || modified != null || version != null || softDelete != null) line("")
            created?.let {
                line("    override fun stampCreated(value: ${entity.simpleName}, now: kotlin.time.Instant): Boolean {")
                line("        value.${it.property} = now")
                line("        return true")
                line("    }")
                line("")
            }
            modified?.let {
                line("    override fun stampModified(value: ${entity.simpleName}, now: kotlin.time.Instant): Boolean {")
                line("        value.${it.property} = now")
                line("        return true")
                line("    }")
                line("")
            }
            version?.let {
                val type = if (it.kotlinType == "Int") "OrmTypes.INT32" else "OrmTypes.INT"
                line("    override fun versionOf(value: ${entity.simpleName}): DbValue? = $type.encode(value.${it.property})")
                line("")
                line("    override fun bumpVersion(value: ${entity.simpleName}): Boolean {")
                line("        value.${it.property} = value.${it.property}.inc()")
                line("        return true")
                line("    }")
                line("")
            }
            softDelete?.let {
                line("    override fun markDeleted(value: ${entity.simpleName}, now: kotlin.time.Instant): Boolean {")
                line("        value.${it.property} = now")
                line("        return true")
                line("    }")
                line("")
            }

            line("    override fun rawIdOf(value: ${entity.simpleName}): Any = value.${id.property}")
            if (id.generated && (id.kotlinType == "Long" || id.kotlinType == "Int")) {
                val zero = if (id.kotlinType == "Long") "0L" else "0"
                val assignment = if (id.kotlinType == "Long") "id" else "id.toInt()"
                line("    override fun isNew(value: ${entity.simpleName}): Boolean = value.${id.property} == $zero")
                line("    override fun assignId(value: ${entity.simpleName}, id: Long) { value.${id.property} = $assignment }")
                line("    override fun hasId(value: ${entity.simpleName}): Boolean = value.${id.property} != $zero")
            }
            line("")
            line("    override fun column(property: String): ColumnInfo? = when (property) {")
            entity.fields.forEach { field ->
                line("        \"${field.property}\" -> ColumnInfo(\"${field.column}\", ${field.ormType})")
            }
            line("        else -> null")
            line("    }")
            line("")

            fun encodeOf(field: FieldModel, owner: String): String =
                if (field.nullable) {
                    "$owner.${field.property}?.let { ${field.ormType}.encode(it) } ?: DbValue.Null"
                } else {
                    "${field.ormType}.encode($owner.${field.property})"
                }

            fun idCast(field: FieldModel): String =
                if (field.nullable) "id as? ${field.kotlinType}" else "id as ${field.kotlinType}"

            if (entity.toOne.isNotEmpty() || entity.toMany.isNotEmpty()) {
                line("    override val associations: List<AssociationMeta<${entity.simpleName}>> = listOf(")
                entity.toOne.forEach { assoc ->
                    val targetName = "${assoc.target.pkg}.${assoc.target.simpleName}"
                    val fk = assoc.fkField
                    line("        ToOneMeta(")
                    line("            property = \"${assoc.raw.property}\",")
                    line("            target = ${targetName}Meta,")
                    line("            cascadeInsert = ${"INSERT" in assoc.raw.cascade},")
                    line("            cascadeUpdate = ${"UPDATE" in assoc.raw.cascade},")
                    line("            cascadeDelete = ${"DELETE" in assoc.raw.cascade},")
                    line("            fkOf = { owner -> ${encodeOf(fk, "owner")} },")
                    line("            accessor = { owner -> owner.${assoc.raw.property} },")
                    line("            replace = { owner, ref -> owner.${assoc.raw.property} = ref as? $targetName },")
                    line("            setFk = { owner, id -> owner.${fk.property} = ${idCast(fk)} },")
                    line("        ),")
                }
                entity.toMany.forEach { assoc ->
                    val targetName = "${assoc.target.pkg}.${assoc.target.simpleName}"
                    val fk = assoc.mappedByField
                    line("        ToManyMeta(")
                    line("            property = \"${assoc.raw.property}\",")
                    line("            target = ${targetName}Meta,")
                    line("            mappedByColumn = \"${fk.column}\",")
                    line("            orphanRemoval = ${assoc.raw.orphanRemoval},")
                    line("            cascadeInsert = ${"INSERT" in assoc.raw.cascade},")
                    line("            cascadeUpdate = ${"UPDATE" in assoc.raw.cascade},")
                    line("            cascadeDelete = ${"DELETE" in assoc.raw.cascade},")
                    line("            accessor = { owner -> owner.${assoc.raw.property} },")
                    line("            replace = { owner, list -> owner.${assoc.raw.property} = owner.${assoc.raw.property}.loadChildren(list) },")
                    line("            attach = { child, id -> (child as $targetName).${fk.property} = ${idCast(fk)} },")
                    line("            fkOf = { child -> ${encodeOf(fk, "(child as $targetName)")} },")
                    line("        ),")
                }
                line("    )")
                line("")
            }
        }

        val reads = entity.fields.mapIndexed { index, field ->
            val accessor = if (field.nullable) "decodeOrNull" else "decode"
            "        ${field.property} = ${field.ormType}.$accessor(row, $index)"
        }.joinToString("\n")

        val assocReads = entity.toMany.joinToString("\n") { assoc ->
            "        ${assoc.raw.property} = moe.lolosia.keel.orm.childrenOf<${assoc.target.pkg}.${assoc.target.simpleName}>()"
        }

        fun writes(fields: List<FieldModel>): String = fields.joinToString(",\n") { field ->
            val expression = if (field.nullable) {
                // 实体列是 var，不能直接 smart cast；用 let 取值
                "value.${field.property}?.let { ${field.ormType}.encode(it) } ?: DbValue.Null"
            } else {
                "${field.ormType}.encode(value.${field.property})"
            }
            "        $expression"
        }

        fun columns(fields: List<FieldModel>): String =
            fields.joinToString(", ") { "\"${it.column}\"" }

        val head = """
            |// 由 keel-orm-ksp 生成，不要手改。
            |package ${entity.pkg}
            |
            |import kotlin.reflect.KClass
            |import moe.lolosia.keel.database.DbValue
            |import moe.lolosia.keel.database.Row
            |import moe.lolosia.keel.orm.*
            |
            |object ${entity.simpleName}Meta : EntityMeta<${entity.simpleName}> {
            |    override val type: KClass<${entity.simpleName}> = ${entity.simpleName}::class
            |    override val table: String = "${entity.table}"
            |    override val columns: List<String> = listOf(${columns(entity.fields)})
            |    override val insertColumns: List<String> = listOf(${columns(insert)})
            |    override val updateColumns: List<String> = listOf(${columns(update)})
            |    override val idColumn: String = "${id.column}"
            |    override val generatedId: Boolean = ${id.generated}
            |
        """.trimMargin()

        val tail = """
            |    override fun new(): ${entity.simpleName} = ${entity.simpleName}()
            |
            |    override fun read(row: Row): ${entity.simpleName} = ${entity.simpleName}().apply {
            |$reads
            |$assocReads
            |    }
            |
            |    override fun writeInsert(value: ${entity.simpleName}): List<DbValue> = listOf(
            |${writes(insert)}
            |    )
            |
            |    override fun writeUpdate(value: ${entity.simpleName}): List<DbValue> = listOf(
            |${writes(update)}
            |    )
            |
            |    override fun idOf(value: ${entity.simpleName}): DbValue =
            |        ${id.ormType}.encode(value.${id.property})
            |}
            |
            |/** 主键是否已赋值；生成主键为默认值时返回 false。 */
            |fun ${entity.simpleName}.hasId(): Boolean = ${entity.simpleName}Meta.hasId(this)
            |
        """.trimMargin()

        return head + extras + tail
    }

    private fun columnsText(entity: EntityModel): String {
        val properties = entity.fields.joinToString("\n\n") { field ->
            "val QueryScope<${entity.simpleName}>.${field.property}: Col<${field.kotlinType}>\n" +
                "    get() = col(\"${field.column}\", ${field.ormType})"
        }
        return """
            |// 由 keel-orm-ksp 生成，不要手改。
            |package ${entity.pkg}
            |
            |import moe.lolosia.keel.orm.*
            |
            |$properties
            |
        """.trimMargin()
    }

    private fun generateBootstrap(entities: List<EntityModel>, dialect: String) {
        val arguments = buildList {
            add(dialect)
            entities.forEach { add("${it.pkg}.${it.simpleName}Meta") }
        }.joinToString(",\n") { "            $it" }

        val text = """
            |// 由 keel-orm-ksp 生成，不要手改。
            |package $BOOTSTRAP_PACKAGE
            |
            |import moe.lolosia.keel.orm.*
            |
            |/** 插件 Worker 启动时登记方言与全部 @Table 实体；重复调用是幂等的。 */
            |object OrmMetaBootstrap {
            |    fun install() {
            |        OrmRuntime.install(
            |$arguments
            |        )
            |    }
            |}
            |
        """.trimMargin()

        val sources = entities.mapNotNull { it.declaration.containingFile }
        write(BOOTSTRAP_PACKAGE, "OrmMetaBootstrap", text, sources, aggregating = true)
    }

    private fun KSAnnotated.hasAnnotation(fqn: String): Boolean =
        annotations.any { it.annotationType.resolve().declaration.qualifiedName?.asString() == fqn }

    private fun KSAnnotated.annotation(fqn: String): KSAnnotation? =
        annotations.firstOrNull {
            it.annotationType.resolve().declaration.qualifiedName?.asString() == fqn
        }

    private fun KSAnnotation.stringArg(name: String): String? =
        arguments.firstOrNull { it.name?.asString() == name }?.value as? String

    private fun KSAnnotation.boolArg(name: String): Boolean =
        arguments.firstOrNull { it.name?.asString() == name }?.value as? Boolean ?: false

    /** 读取枚举数组参数；只保留 CascadeType 的三个名字。 */
    private fun KSAnnotation.enumSetArg(name: String): Set<String> {
        val values = arguments.firstOrNull { it.name?.asString() == name }?.value as? List<*> ?: return emptySet()
        return values.mapNotNull { value ->
            when (value) {
                is KSType -> value.declaration.simpleName.asString()
                is KSDeclaration -> value.simpleName.asString()
                else -> value?.toString()?.substringAfterLast('.')?.trimEnd(')', ']')
            }
        }.filter { it == "INSERT" || it == "UPDATE" || it == "DELETE" }.toSet()
    }

    private fun KSDeclaration.stringArgument(fqn: String): String? =
        annotations.firstOrNull {
            it.annotationType.resolve().declaration.qualifiedName?.asString() == fqn
        }?.arguments?.firstOrNull()?.value as? String

    private fun KSPropertyDeclaration.columnName(): String? {
        val annotation = annotations.firstOrNull {
            it.annotationType.resolve().declaration.qualifiedName?.asString() == COLUMN_ANNOTATION
        } ?: return null
        val argument = annotation.arguments.firstOrNull { it.name?.asString() == "name" }
            ?: annotation.arguments.firstOrNull()
        return (argument?.value as? String)?.takeIf { it.isNotBlank() }
    }

    private fun snakeCase(name: String): String = buildString {
        name.forEachIndexed { index, char ->
            if (char.isUpperCase()) {
                val previous = name.getOrNull(index - 1)
                if (previous != null && (previous.isLowerCase() || previous.isDigit())) append('_')
                append(char.lowercaseChar())
            } else {
                append(char)
            }
        }
    }
}
