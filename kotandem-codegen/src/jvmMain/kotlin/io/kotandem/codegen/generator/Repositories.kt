package io.kotandem.codegen.generator

import java.io.File
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtTypeAlias

/** 将构造参数、数据库列和写入权限绑定在同一份描述中。 */
private class Property(
    val name: String,
    val type: String,
    val column: String,
    val key: Boolean,
    val writable: Boolean,
    val managed: String?,
)

/** 提供经过检查的投影与主键，供表映射和方法生成共用。 */
private class Model(
    val name: String,
    val table: String,
    val fields: List<Property>,
    val importPath: String? = null,
) {
    val id = requireNotNull(fields.singleOrNull { it.key }) { "$name: expected exactly one @Id" }
    val mapping = "${name}Table"
    val version = fields.singleOrNull { it.managed == "version" }

    init {
        val roles = fields.mapNotNull { it.managed }
        require(roles.size == roles.distinct().size) { "$name: duplicate managed column" }
    }
}

private val managedRoles = mapOf(
    "Version" to "version", "SoftDelete" to "deleted", "CreatedAt" to "createdAt", "UpdatedAt" to "updatedAt",
)
private val sqlName = Regex("[a-z][a-z0-9_]{0,62}")
private val propertyName = Regex("[a-z][a-zA-Z0-9]*")
private val modelName = Regex("[A-Z][a-zA-Z0-9]*")
private val scalar = Regex("(String|Long|Int|Boolean)\\??")
private const val ANNOTATION_PACKAGE = "io.kotandem.data.annotation"

internal fun generateRepositories(args: List<String>) {
    val (pkg, directory, output) = args
    val dirFile = File(directory)
    val sources = requireNotNull(dirFile.listFiles()).filter { it.isFile && it.extension == "kt" }
        .associate { it.name to it.readText() }
    val sourceRoot = deriveKotlinSourceRoot(dirFile, pkg)
    val externalSources = discoverImportedEntitySources(sources, sourceRoot)
    val result = renderRepositories(pkg, sources, externalSources)
    val file = File(output, "GeneratedRepositories.kt")
    file.parentFile.mkdirs()
    if (!file.exists() || file.readText() != result) file.writeText(result)
}

/** 支持同包与显式导入的跨包实体，以及基础标量顶层类型别名展开。 */
internal fun renderRepositories(
    pkg: String,
    sources: Map<String, String>,
    externalSources: Map<String, String> = emptyMap(),
): String = withKotlinParser { parser ->
    require(pkg.matches(packagePattern)) { "Invalid persistence package" }
    val entities = mutableMapOf<String, Model>()
    val interfaces = mutableListOf<Triple<KtClass, String, Map<String, String>>>()
    val names = mutableSetOf<String>()
    val scalarAliases = collectScalarAliases(sources.values + externalSources.values, parser)
    for ((fqcn, source) in externalSources.toSortedMap()) {
        val file = parser.createFile("${fqcn.substringAfterLast('.')}.kt", source.replace("\r\n", "\n"))
        val error = PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java)
        require(error == null) { "$fqcn: ${error?.errorDescription}" }
        val filePkg = file.packageFqName.asString()
        val imports = file.explicitImports(fqcn)
        for (type in file.declarations.filterIsInstance<KtClass>()) {
            val tags = type.tags(imports)
            val entity = tags["Entity"] ?: continue
            val name = type.nameIdentifier?.text.orEmpty()
            if ("$filePkg.$name" != fqcn) continue
            require(modelName.matches(name) && names.add(name) && type.typeParameters.isEmpty() &&
                !type.hasModifier(KtTokens.PRIVATE_KEYWORD) && type.superTypeListEntries.isEmpty() &&
                tags["Repository"] == null) { "$fqcn: invalid or duplicate persistence type $name" }
            entities[name] = parseEntityModel(type, entity, imports, scalarAliases, importPath = fqcn)
        }
    }
    for ((filename, source) in sources.toSortedMap()) {
        val file = parser.createFile(filename, source.replace("\r\n", "\n"))
        val error = PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java)
        require(error == null) { "$filename: ${error?.errorDescription}" }
        require(file.packageFqName.asString() == pkg) { "$filename: expected package $pkg" }
        val imports = file.explicitImports(filename)
        for (type in file.declarations.filterIsInstance<KtClass>()) {
            val tags = type.tags(imports)
            val entity = tags["Entity"]
            val repository = tags["Repository"]
            if (entity == null && repository == null) continue
            val name = type.nameIdentifier?.text.orEmpty()
            require(modelName.matches(name) && names.add(name) && type.typeParameters.isEmpty() &&
                !type.hasModifier(KtTokens.PRIVATE_KEYWORD) && type.superTypeListEntries.isEmpty() &&
                (entity == null || repository == null)) { "$filename: invalid or duplicate persistence type $name" }
            if (entity != null) {
                entities[name] = parseEntityModel(type, entity, imports, scalarAliases)
            } else {
                require(type.isInterface() && type.declarations.isNotEmpty() && !type.isSealed()) { "$name: expected repository interface" }
                val ref = requireNotNull(repository).arguments("entity").getValue("entity")
                require(ref.endsWith("::class")) { "$name: expected entity class literal" }
                interfaces.add(Triple(type, ref.removeSuffix("::class"), imports))
            }
        }
    }
    require(entities.isNotEmpty()) { "No @Entity declarations in $pkg" }
    val usesDataSources = interfaces.any { (api, _, imports) ->
        api.tags(imports).containsKey("DataSource") ||
            api.declarations.filterIsInstance<KtNamedFunction>().any { it.tags(imports).containsKey("DataSource") }
    }
    buildString {
        appendLine("// Generated by KoTandem repositories.")
        appendLine("package $pkg")
        appendLine()
        for (externalImport in entities.values.mapNotNull { it.importPath }.distinct().sorted()) {
            appendLine("import $externalImport")
        }
        appendLine("import io.kotandem.data.repository.Column")
        if (entities.values.any { model -> model.fields.any { it.managed != null } }) {
            appendLine("import io.kotandem.data.repository.ManagedColumns")
        }
        appendLine("import io.kotandem.data.repository.SqlTable")
        appendLine("import io.kotandem.data.repository.repository")
        appendLine("import io.kotandem.data.schema.ColumnSchema")
        appendLine("import io.kotandem.data.schema.ScalarType")
        appendLine("import io.kotandem.data.schema.TableSchema")
        appendLine("import io.kotandem.data.statement.SqlParameter")
        appendLine("import io.kotandem.data.transaction.RepositoryContext")
        if (usesDataSources) appendLine("import io.kotandem.data.transaction.DataSourceRegistry")
        appendLine()
        appendLine("/** 服务端启动时需要核对的实体投影。 */")
        appendLine("internal val generatedSchema = listOf(")
        for (model in entities.values) {
            appendLine("    TableSchema(\"${model.table}\", \"${model.id.column}\", listOf(")
            for (field in model.fields) {
                val scalar = field.type.removeSuffix("?").uppercase()
                appendLine("        ColumnSchema(\"${field.column}\", ScalarType.$scalar, ${field.type.endsWith('?')}, ${field.writable || field.managed != null}),")
            }
            appendLine("    )),")
        }
        appendLine(")")
        for (model in entities.values) {
            require(names.add(model.mapping)) { "Duplicate generated name: ${model.mapping}" }
            renderTable(model)
        }
        for ((api, entity, imports) in interfaces) {
            val model = requireNotNull(entities[entity]) { "${api.name}: unknown entity $entity" }
            val name = "Generated${api.name}"
            require(names.add(name)) { "Duplicate generated name: $name" }
            val sourceTag = api.tags(imports)["DataSource"]
            val interfaceSource = dataSourceLiteral(sourceTag)
            val sourceAware = interfaceSource != null ||
                api.declarations.filterIsInstance<KtNamedFunction>().any { it.tags(imports).containsKey("DataSource") }
            appendLine()
            classDoc(name, "使用调用方的数据库或已有事务执行 ${api.name} 声明的操作。")
            if (sourceAware) {
                appendLine("internal class $name(private val _sources: DataSourceRegistry) : ${api.name} {")
            } else {
                appendLine("internal class $name(private val _context: RepositoryContext) : ${api.name} {")
            }
            val methods = mutableSetOf<String>()
            for (method in api.declarations) {
                require(method is KtNamedFunction && methods.add(method.name.orEmpty())) { "${api.name}: expected distinct methods" }
                val methodSource = dataSourceLiteral(method.tags(imports)["DataSource"])
                val source = methodSource ?: interfaceSource
                if (sourceAware && source == null) {
                    throw IllegalArgumentException("${api.name}.${method.name}: expected @DataSource on the repository or every method")
                }
                renderOperation(method, model, source, scalarAliases)
            }
            appendLine("}")
        }
    }
}

private fun KtAnnotated.tags(imports: Map<String, String>): Map<String, KtAnnotationEntry> = buildMap {
    for (entry in annotationEntries) {
        val name = entry.shortName?.asString() ?: continue
        if (name !in managedRoles && name !in setOf("Entity", "Repository", "ColumnName", "Id", "Writable", "DataSource")) continue
        require(entry.typeReference?.text == name && imports[name] == "$ANNOTATION_PACKAGE.$name" &&
            entry.useSiteTarget == null && put(name, entry) == null) { "Expected explicitly imported @$name" }
    }
}

private fun KtAnnotationEntry.arguments(vararg names: String): Map<String, String> = buildMap {
    require(valueArguments.size == names.size) { "Expected ${names.joinToString()}" }
    valueArguments.forEachIndexed { index, argument ->
        val name = argument.getArgumentName()?.asName?.asString() ?: names[index]
        require(name in names && put(name, argument.getArgumentExpression()?.text.orEmpty()) == null) { "Invalid annotation argument: $name" }
    }
}

private fun String.literal(): String {
    val value = removeSurrounding("\"")
    require(this == "\"$value\"" && sqlName.matches(value)) { "Expected a literal SQL identifier" }
    return value
}

private fun dataSourceLiteral(annotation: KtAnnotationEntry?): String? {
    if (annotation == null) return null
    val raw = annotation.arguments("name").getValue("name")
    val value = raw.removeSurrounding("\"")
    require(raw == "\"$value\"" && Regex("[a-z][a-z0-9_-]{0,63}").matches(value)) {
        "Expected a literal data source name"
    }
    return value
}

private fun KtParameter.property(
    imports: Map<String, String>,
    scalarAliases: Map<String, String> = emptyMap(),
): Property {
    val name = nameIdentifier?.text.orEmpty()
    val type = expandScalarAlias(typeReference?.text.orEmpty(), scalarAliases)
    require(propertyName.matches(name) && name != "mapping" && hasValOrVar() && !isMutable && scalar.matches(type)) {
        "$name: expected immutable scalar constructor property"
    }
    val tags = tags(imports)
    val key = "Id" in tags
    val writable = "Writable" in tags
    require(!key || !writable && !type.endsWith('?')) { "$name: @Id cannot be nullable or writable" }
    val column = tags["ColumnName"]?.arguments("name")?.getValue("name")?.literal()
        ?: name.replace(Regex("[A-Z]")) { "_" + it.value.lowercase() }
    require(sqlName.matches(column)) { "$name: invalid column" }
    val roles = tags.keys.mapNotNull { managedRoles[it] }
    require(roles.size <= 1) { "$name: conflicting managed annotations" }
    val role = roles.singleOrNull()
    if (role != null) {
        val expected = if (role == "deleted") "Boolean" else "Long"
        require(!key && !writable && type == expected) { "$name: $role must be a read-only $expected" }
    }
    return Property(name, type, column, key, writable, role)
}

private fun StringBuilder.renderTable(model: Model) {
    appendLine()
    classDoc(model.mapping, "定义 ${model.table} 的显式投影、主键与写入白名单。")
    appendLine("internal object ${model.mapping} {")
    for (field in model.fields) {
        appendLine("    val ${field.name} = Column<${field.type}>(\"${field.column}\", SqlParameter::${field.type.codec()})")
    }
    val projection = model.fields.joinToString { it.name }
    val writes = model.fields.filter { it.writable }.joinToString { it.name }
    val managed = model.fields.mapNotNull { field -> field.managed?.let { "$it = ${field.name}" } }
    val policy = if (managed.isEmpty()) "" else ", ManagedColumns(${managed.joinToString()})"
    appendLine("    val mapping = SqlTable(\"${model.table}\", ${model.id.name}, listOf($projection), setOf($writes)$policy) {")
    appendLine("        ${model.name}(")
    for (field in model.fields) {
        val read = field.type.codec() + if (field.type.endsWith('?')) "OrNull" else ""
        appendLine("            ${field.name} = $read(\"${field.column}\"),")
    }
    appendLine("        )")
    appendLine("    }")
    appendLine("}")
}

private fun parseEntityModel(
    type: KtClass,
    entity: KtAnnotationEntry,
    imports: Map<String, String>,
    scalarAliases: Map<String, String>,
    importPath: String? = null,
): Model {
    val name = type.nameIdentifier?.text.orEmpty()
    require(!type.isInterface() && !type.isEnum() && !type.isAnnotation() && !type.isSealed() &&
        !type.hasModifier(KtTokens.ABSTRACT_KEYWORD) &&
        type.primaryConstructor?.hasModifier(KtTokens.PRIVATE_KEYWORD) != true &&
        type.primaryConstructor?.hasModifier(KtTokens.PROTECTED_KEYWORD) != true) {
        "$name: expected a concrete class with an accessible constructor"
    }
    val args = entity.arguments("table", "schema")
    val table = args.getValue("table").literal()
    val schema = args.getValue("schema").literal()
    val fields = type.primaryConstructorParameters.map { it.property(imports, scalarAliases) }
    require(fields.map { it.column }.distinct().size == fields.size) { "$name: duplicate column" }
    return Model(name, "$schema.$table", fields, importPath)
}

private fun deriveKotlinSourceRoot(packageDir: File, pkg: String): File? {
    val normalized = packageDir.normalize().path.replace('\\', '/')
    val suffix = "/" + pkg.replace('.', '/')
    return if (normalized.endsWith(suffix)) File(normalized.removeSuffix(suffix)) else null
}

private fun discoverImportedEntitySources(sources: Map<String, String>, sourceRoot: File?): Map<String, String> {
    if (sourceRoot == null || !sourceRoot.isDirectory) return emptyMap()
    val importPattern = Regex("(?m)^\\s*import\\s+([a-z][a-z0-9]*(?:\\.[a-z][a-z0-9]*)+\\.[A-Z][A-Za-z0-9]*)\\s*$")
    val repoEntityPattern = Regex("@Repository\\s*\\(\\s*([A-Z][A-Za-z0-9]*)::class\\s*\\)")
    val result = linkedMapOf<String, String>()
    for (source in sources.values) {
        val imports = importPattern.findAll(source).associate { m ->
            val fqcn = m.groupValues[1]
            fqcn.substringAfterLast('.') to fqcn
        }
        for (match in repoEntityPattern.findAll(source)) {
            val shortName = match.groupValues[1]
            val fqcn = imports[shortName] ?: continue
            if (fqcn in result) continue
            val candidate = File(sourceRoot, "${fqcn.replace('.', '/')}.kt")
            if (candidate.isFile) result[fqcn] = candidate.readText()
        }
    }
    return result
}

private fun collectScalarAliases(
    sources: Iterable<String>,
    parser: org.jetbrains.kotlin.psi.KtPsiFactory,
): Map<String, String> {
    val raw = linkedMapOf<String, String>()
    for ((index, source) in sources.withIndex()) {
        val file = parser.createFile("Alias$index.kt", source.replace("\r\n", "\n"))
        for (alias in file.declarations.filterIsInstance<KtTypeAlias>()) {
            val name = alias.name ?: continue
            if (alias.typeParameters.isNotEmpty()) continue
            val target = alias.getTypeReference()?.text?.trim() ?: continue
            raw.putIfAbsent(name, target)
        }
    }
    if (raw.isEmpty()) return emptyMap()
    val resolved = linkedMapOf<String, String>()
    for (name in raw.keys) {
        var current = name
        var nullable = false
        val seen = mutableSetOf<String>()
        while (seen.add(current)) {
            val target = raw[current] ?: break
            val stripped = target.removeSuffix("?")
            if (target.endsWith("?")) nullable = true
            current = stripped
        }
        val candidate = if (nullable) "$current?" else current
        if (scalar.matches(candidate)) resolved[name] = candidate
    }
    return resolved
}

private fun expandScalarAlias(rawType: String, aliases: Map<String, String>): String {
    val trimmed = rawType.trim()
    val outerNullable = trimmed.endsWith("?")
    val base = trimmed.removeSuffix("?")
    val expanded = aliases[base] ?: return trimmed
    return if (outerNullable && !expanded.endsWith("?")) "$expanded?" else expanded
}

private fun StringBuilder.renderOperation(
    fn: KtNamedFunction,
    model: Model,
    dataSource: String? = null,
    scalarAliases: Map<String, String> = emptyMap(),
) {
    val name = fn.nameIdentifier?.text.orEmpty()
    require(fn.hasModifier(KtTokens.SUSPEND_KEYWORD) && !fn.hasBody() && fn.receiverTypeReference == null &&
        fn.typeParameters.isEmpty() && fn.contextParameters.isEmpty() && propertyName.matches(name)) {
        "$name: expected abstract suspend method"
    }
    val params = fn.valueParameters.map {
        val param = it.nameIdentifier?.text.orEmpty()
        require(propertyName.matches(param) && !it.isVarArg && !it.hasDefaultValue()) { "$name: invalid parameter" }
        param to expandScalarAlias(it.typeReference?.text.orEmpty(), scalarAliases)
    }
    require(params.distinctBy { it.first }.size == params.size) { "$name: duplicate parameter" }
    val id = model.id.name to model.id.type
    val prefix = if (name == "updateById" || name == "deleteById") {
        listOfNotNull(id, model.version?.let { it.name to it.type })
    } else listOf(id)
    val arguments = prefix.joinToString { it.first }
    val result = fn.typeReference?.text.orEmpty()
    val call = when (name) {
        "findById", "deleteById" -> {
            require(params == prefix && result == "${model.name}?") { "$name: expected ($arguments) and nullable entity" }
            "$name($arguments)"
        }
        "insertAll", "updateAll" -> {
            if (name == "updateAll") {
                require(model.version == null && model.fields.any { it.writable }) {
                    "$name: expected writable columns and no version column"
                }
            }
            require(params == listOf("rows" to "List<${model.name}>") && result == "Int") {
                "$name: expected rows: List<${model.name}> returning Int"
            }
            val writes = model.fields.filter { it.writable }.joinToString("\n") {
                "                set(${model.mapping}.${it.name}, row.${it.name})"
            }
            val call = "$name(rows, { it.${model.id.name} })"
            if (writes.isEmpty()) "$call { }" else "$call { row ->\n$writes\n            }"
        }
        "updateById", "insert" -> {
            val expected = if (name == "insert") model.name else "${model.name}?"
            require(params.take(prefix.size) == prefix && result == expected && (name == "insert" || params.size > prefix.size)) {
                "$name: expected ($arguments), writable fields and $expected"
            }
            val writes = params.drop(prefix.size).joinToString("\n") { (param, type) ->
                require(model.fields.any { it.name == param && it.writable && it.type == type }) { "$name: invalid writable field $param" }
                "                set(${model.mapping}.$param, $param)"
            }
            "$name($arguments) {\n$writes\n            }"
        }
        else -> {
            val field = model.fields.singleOrNull { "findBy" + it.name.replaceFirstChar(Char::uppercase) == name }
            require(field != null && params == listOf(field.name to field.type, "limit" to "Int", "offset" to "Long")) {
                "$name: expected findBy<Field>(field, limit, offset)"
            }
            val operation = when (result) {
                "List<${model.name}>" -> "list"
                "Page<${model.name}>" -> {
                    require(fn.containingKtFile.explicitImports(name)["Page"] == "io.kotandem.data.repository.Page") {
                        "$name: import io.kotandem.data.repository.Page"
                    }
                    "page"
                }
                else -> throw IllegalArgumentException("$name: expected List or Page of ${model.name}")
            }
            "$operation(limit, offset) { eq(${model.mapping}.${field.name}, ${field.name}) }"
        }
    }
    val parameters = params.joinToString { (key, type) -> "$key: $type" }
    val returnType = if (result.startsWith("Page<")) "io.kotandem.data.repository.$result" else result
    appendLine("    override suspend fun $name($parameters): $returnType =")
    val writeOperation = name != "findById" && !name.startsWith("findBy")
    val source = when {
        dataSource == null -> null
        writeOperation -> "_sources.forWrite(\"$dataSource\")"
        else -> "_sources.forRead(\"$dataSource\")"
    }
    if (name == "findById") {
        val context = source ?: "_context"
        appendLine("        ${model.mapping}.mapping.findById($context, $arguments)")
        return
    }
    appendLine("        ${source ?: "_context"}.withSession {")
    appendLine("            repository(${model.mapping}.mapping).$call")
    appendLine("        }")
}
