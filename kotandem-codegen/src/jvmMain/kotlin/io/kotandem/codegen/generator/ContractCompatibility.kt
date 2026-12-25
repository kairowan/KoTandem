package io.kotandem.codegen.generator

import java.io.File
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeReference

internal const val CONTRACT_MANIFEST_FORMAT = "kotandem-contract-manifest"
internal const val CONTRACT_MANIFEST_VERSION = 1

private val manifestJson = Json { prettyPrint = true }
private val apiNamePattern = Regex("([a-z][a-z0-9]*\\.)+[A-Z][a-zA-Z0-9]*")
private val opaqueFieldAnnotations = setOf(
    "SerialName", "SerialInfo", "Transient", "Contextual", "Required", "EncodeDefault",
)
private val constraintKinds = setOf(
    "not_blank", "length", "no_control_characters", "trimmed", "range", "size", "matches",
)
private val canonicalTypeNames = buildMap {
    for (name in listOf("String", "Boolean", "Char", "Byte", "Short", "Int", "Long", "Float", "Double", "Unit")) {
        put(name, "kotlin.$name")
        put("kotlin.$name", "kotlin.$name")
    }
    put("ByteArray", "kotlin.ByteArray")
    put("kotlin.ByteArray", "kotlin.ByteArray")
    for (name in listOf("List", "Set", "Map")) {
        put(name, "kotlin.collections.$name")
        put("kotlin.collections.$name", "kotlin.collections.$name")
    }
}
private val builtinContractNames = canonicalTypeNames.values.toSet()

/** 汇总已登记接口的源级契约，类型表按键名排序保存可引用的 DTO 结构。 */
internal data class ContractManifest(
    val apis: List<ContractApi>,
    val types: List<ContractType>,
)

/** 记录一个登记接口的全名和按路由排序的方法。 */
internal data class ContractApi(val name: String, val methods: List<ContractMethod>)

/** 描述单个 RPC 路由的传输、访问策略、参数与返回类型。 */
internal data class ContractMethod(
    val method: String,
    val route: String,
    val streaming: Boolean,
    val anonymous: Boolean,
    val readOnly: Boolean,
    val idempotent: Boolean,
    val roles: List<String>,
    val permissions: List<String>,
    val parameters: List<ContractParameter>,
    val returns: ContractTypeRef,
    val httpMethod: String? = null,
    val httpPath: String? = null,
    val response: String? = null,
    val roleGroups: List<List<String>> = emptyList(),
    val permissionGroups: List<List<String>> = emptyList(),
    val apiVersion: String? = null,
    val deprecatedSince: String? = null,
    val deprecatedReplacement: String? = null,
    val errorCodes: List<String> = emptyList(),
)

/** 保留参数声明顺序、JSON 字段名和校验约束。 */
internal data class ContractParameter(
    val name: String,
    val type: ContractTypeRef,
    val constraints: List<ContractConstraint>,
    val binding: String? = null,
    val externalName: String? = null,
)

/** 记录 DTO 字段的序列化名、类型、默认值标记及校验约束。 */
internal data class ContractField(
    val name: String,
    val type: ContractTypeRef,
    val defaultValue: Boolean,
    val constraints: List<ContractConstraint>,
)

/** 以结构化名称表达可解析类型；无法解析时以 raw 保存完整签名文本。 */
internal data class ContractTypeRef(
    val name: String,
    val nullable: Boolean = false,
    val arguments: List<ContractTypeRef> = emptyList(),
    val raw: Boolean = false,
) {
    /** 渲染人类可读的类型签名。 */
    fun render(): String = if (raw) {
        name
    } else buildString {
        append(name)
        if (arguments.isNotEmpty()) append(arguments.joinToString(", ", "<", ">") { it.render() })
        if (nullable) append('?')
    }
}

/** 保存单个校验注解的稳定编码，边界与正则按约束种类出现。 */
internal data class ContractConstraint(
    val kind: String,
    val minimum: Long? = null,
    val maximum: Long? = null,
    val pattern: String? = null,
)

/** 保存一个被引用声明：class 有字段，enum 有枚举名，其余以签名文本保守记录。 */
internal data class ContractType(
    val name: String,
    val kind: String,
    val fields: List<ContractField> = emptyList(),
    val enumValues: List<String> = emptyList(),
    val signature: String? = null,
)

/** 从 commonMain 源根读取登记接口及其可达 DTO，生成稳定排序的契约清单。 */
internal fun generateContractManifest(sourceRoot: File, apis: List<String>): ContractManifest {
    require(sourceRoot.isDirectory) { "Contract source root not found: ${sourceRoot.path}" }
    val names = apis.sorted()
    require(names.isNotEmpty()) { "No RPC APIs registered for the contract manifest" }
    require(names.distinct().size == names.size) { "Duplicate RPC API registration" }
    val declarations = scanContractDeclarations(sourceRoot)
    val contracts = names.map { api ->
        require(api.matches(apiNamePattern)) { "Invalid RPC interface name: $api" }
        val source = File(sourceRoot, api.replace('.', '/') + ".kt")
        require(source.isFile) { "RPC API source not found for $api: ${source.path}" }
        val parsed = parseApi(api, source.readText(), sourceRoot)
        ContractApi(api, parsed.methods.sortedBy { it.route }.map { it.toContractMethod() })
    }
    val routes = mutableSetOf<String>()
    for (api in contracts) {
        for (method in api.methods) {
            require(routes.add(method.route)) { "Duplicate RPC route ${method.route}" }
        }
    }
    val referenced = linkedSetOf<String>()
    val external = linkedSetOf<String>()
    for (api in contracts) {
        for (method in api.methods) {
            for (parameter in method.parameters) {
                collectReferenced(parameter.type, declarations, referenced, external)
            }
            collectReferenced(method.returns, declarations, referenced, external)
        }
    }
    val types = (referenced + external).map { name ->
        declarations[name] ?: ContractType(name, "signature", signature = name)
    }.sortedBy { it.name }
    return ContractManifest(contracts, types)
}

/** 扫描 commonMain 源根中可作为 DTO 的声明；不解析跨文件继承或自定义序列化器。 */
private fun scanContractDeclarations(root: File): Map<String, ContractType> {
    val files = root.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .sortedBy { it.path }
        .toList()
    require(files.isNotEmpty()) { "No Kotlin contract sources in ${root.path}" }
    return withKotlinParser { parser ->
        val sources = files.map { file ->
            val source = parser.createFile(file.name, file.readText().replace("\r\n", "\n"))
            val error = PsiTreeUtil.findChildOfType(source, PsiErrorElement::class.java)
            require(error == null) { "${file.path}: ${error?.errorDescription}" }
            ParsedContractFile(file, source, source.packageFqName.asString())
        }
        val localNames = sources.flatMap { parsed ->
            parsed.source.declarations.filterIsInstance<KtClassOrObject>().mapNotNull { it.name }
                .plus(parsed.source.declarations.filterIsInstance<KtTypeAlias>().mapNotNull { it.name })
                .map { parsed.packageName to it }
        }.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
        val declarations = linkedMapOf<String, ContractType>()
        for (parsed in sources) {
            val imports = parsed.source.contractTypeImports().toMutableMap()
            for (name in localNames[parsed.packageName].orEmpty()) {
                imports.putIfAbsent(name, "${parsed.packageName}.$name")
            }
            for (declaration in parsed.source.declarations) {
                val type = when (declaration) {
                    is KtClass -> declaration.name?.let { name ->
                        contractType(parsed.packageName, name, declaration, imports)
                    }
                    is KtTypeAlias -> declaration.name?.let { name ->
                        val qualified = "${parsed.packageName}.$name"
                        ContractType(qualified, "signature", signature = normalizeSignature(declaration.text))
                    }
                    else -> null
                } ?: continue
                require(declarations.put(type.name, type) == null) { "Duplicate contract type ${type.name}" }
            }
        }
        declarations
    }
}

/** 保存已解析文件及其原路径，用于诊断。 */
private data class ParsedContractFile(val path: File, val source: KtFile, val packageName: String)

/** 尽量以主构造器属性表达 DTO；泛型、继承和自定义序列化等情况退回签名文本。 */
private fun contractType(
    packageName: String,
    name: String,
    klass: KtClass,
    imports: Map<String, String>,
): ContractType {
    val qualified = "$packageName.$name"
    if (klass.isEnum()) {
        val values = klass.body?.declarations?.filterIsInstance<KtEnumEntry>()?.mapNotNull { it.name }.orEmpty()
        return ContractType(qualified, "enum", enumValues = values)
    }
    val hasNonValidatableSuper = klass.superTypeListEntries.any { entry ->
        val ref = entry.typeReference?.text?.trim()
        val isValidatable = ref == "io.kotandem.contract.validation.Validatable" ||
            (ref == "Validatable" && imports["Validatable"] == "io.kotandem.contract.validation.Validatable")
        !isValidatable
    }
    val unsupported = klass.isInterface() || klass.isAnnotation() || klass.isSealed() || klass.isInner() ||
        klass.isInline() || klass.isValue() || klass.typeParameters.isNotEmpty() || !klass.hasPrimaryConstructor() ||
        hasNonValidatableSuper || klass.contextReceivers.isNotEmpty() ||
        klass.body?.declarations?.any { it is KtProperty } == true || hasUnsupportedSerialization(klass)
    if (unsupported) return ContractType(qualified, "signature", signature = opaqueClassSignature(klass))
    val fields = klass.primaryConstructorParameters.mapNotNull { parameter ->
        val field = parameter.nameIdentifier?.text ?: return@mapNotNull null
        if (!parameter.hasValOrVar()) return@mapNotNull null
        val rules = parseValidationAnnotations(parameter.annotationEntries, imports, "$qualified.$field", false)
        ContractField(
            name = field,
            type = contractTypeRef(parameter.typeReference, imports),
            defaultValue = parameter.hasDefaultValue(),
            constraints = rules.map { it.toContractConstraint() }.sortedConstraints(),
        )
    }.sortedBy { it.name }
    return ContractType(qualified, "class", fields = fields)
}

/** 识别会改变序列化字段名或结构、但当前扫描器不展开的注解。 */
private fun hasUnsupportedSerialization(klass: KtClass): Boolean {
    val customSerializer = klass.annotationEntries.any { entry ->
        entry.shortName?.asString() == "Serializable" &&
            entry.valueArguments.any { it.getArgumentName()?.asName?.asString() == "with" }
    }
    if (customSerializer) return true
    return klass.primaryConstructorParameters.any { parameter ->
        parameter.annotationEntries.any { it.shortName?.asString() in opaqueFieldAnnotations }
    }
}

/** 为无法展开的类生成只依赖声明结构的可读签名，避免把方法体写进清单。 */
private fun opaqueClassSignature(klass: KtClass): String = buildString {
    val modifier = klass.modifierList?.text?.let(::normalizeSignature).orEmpty()
    if (modifier.isNotEmpty()) append(modifier).append(' ')
    append(
        when {
            klass.isInterface() -> "interface "
            klass.isEnum() -> "enum class "
            klass.isAnnotation() -> "annotation class "
            else -> "class "
        },
    )
    append(klass.name.orEmpty())
    klass.typeParameterList?.text?.let { append(normalizeSignature(it)) }
    klass.primaryConstructor?.valueParameterList?.text?.let { append(normalizeSignature(it)) }
    if (klass.superTypeListEntries.isNotEmpty()) {
        append(" : ").append(klass.superTypeListEntries.joinToString(", ") { it.text })
    }
    for (property in klass.body?.declarations?.filterIsInstance<KtProperty>().orEmpty()) {
        append(' ').append(normalizeSignature(property.text))
    }
}

private fun normalizeSignature(text: String): String =
    text.replace(Regex("\\s+"), " ").trim()

/** 展开显式导入和同包类型名；通配导入留给签名文本兜底。 */
private fun KtFile.contractTypeImports(): Map<String, String> {
    val imports = mutableMapOf<String, String>()
    for (directive in importDirectives) {
        if (directive.isAllUnder) continue
        val path = directive.importedFqName?.asString() ?: continue
        val name = directive.alias?.name ?: path.substringAfterLast('.')
        imports[name] = path
    }
    return imports
}

/** 把字段或方法的类型转成结构化引用；语法无法解析时保留完整签名文本。 */
private fun contractTypeRef(reference: KtTypeReference?, imports: Map<String, String>): ContractTypeRef {
    val type = parseValueType(reference, imports, strict = false)
    if (type == null) {
        return ContractTypeRef(
            normalizeSignature(reference?.text ?: "Unknown"),
            raw = true,
        )
    }
    return contractTypeRef(type)
}

private fun contractTypeRef(type: ValueType): ContractTypeRef {
    val canonical = canonicalTypeNames[type.name] ?: type.name.takeIf { it.contains('.') }
        ?: return ContractTypeRef(type.render(), raw = true)
    return ContractTypeRef(
        name = canonical,
        nullable = type.nullable,
        arguments = type.arguments.map { contractTypeRef(it) },
    )
}

private fun ValidationRule.toContractConstraint(): ContractConstraint =
    when (constraint) {
        ValidationConstraint.Length, ValidationConstraint.Size, ValidationConstraint.Range ->
            ContractConstraint(constraint.code, minimum = minimum, maximum = maximum)
        ValidationConstraint.Matches -> ContractConstraint(constraint.code, pattern = pattern)
        else -> ContractConstraint(constraint.code)
    }

private fun List<ContractConstraint>.sortedConstraints(): List<ContractConstraint> =
    sortedWith(
        compareBy<ContractConstraint> { it.kind }
            .thenBy { it.minimum }
            .thenBy { it.maximum }
            .thenBy { it.pattern.orEmpty() },
    )

private fun Method.toContractMethod(): ContractMethod = ContractMethod(
    method = name,
    route = route,
    streaming = streaming,
    anonymous = anonymous,
    readOnly = readOnly,
    idempotent = idempotent,
    roles = roles.sorted(),
    permissions = permissions.sorted(),
    parameters = params.map { parameter ->
        ContractParameter(
            name = parameter.name,
            type = contractTypeRef(parameter.valueType),
            constraints = parameter.rules.map { it.toContractConstraint() }.sortedConstraints(),
            binding = parameter.binding?.name?.lowercase(),
            externalName = if (parameter.binding != null) parameter.externalName else null,
        )
    },
    returns = contractTypeRef(resultType),
    httpMethod = http?.verb,
    httpPath = http?.path,
    response = responseCodec,
    roleGroups = roleGroups.map { it.sorted() },
    permissionGroups = permissionGroups.map { it.sorted() },
    apiVersion = apiVersion,
    deprecatedSince = deprecatedSince,
    deprecatedReplacement = deprecatedReplacement,
    errorCodes = errorCodes.distinct().sorted(),
)

/** 沿类型引用和 DTO 字段收集可达声明，同时记录无源声明的外部类型签名。 */
private fun collectReferenced(
    reference: ContractTypeRef,
    declarations: Map<String, ContractType>,
    referenced: MutableSet<String>,
    external: MutableSet<String>,
) {
    if (reference.raw) return
    for (argument in reference.arguments) collectReferenced(argument, declarations, referenced, external)
    if (reference.name in builtinContractNames) return
    val declaration = declarations[reference.name]
    if (declaration != null) {
        if (!referenced.add(reference.name)) return
        if (declaration.kind == "class") {
            for (field in declaration.fields) collectReferenced(field.type, declarations, referenced, external)
        }
    } else if (reference.name.contains('.')) {
        external += reference.name
    }
}

/** 以稳定缩进编码完整清单；同一语义输入产生逐字节相同的输出。 */
internal fun encodeContractManifest(manifest: ContractManifest): String =
    manifestJson.encodeToString(JsonElement.serializer(), manifest.toJson()) + "\n"

private fun ContractManifest.toJson(): JsonObject = buildJsonObject {
    put("format", CONTRACT_MANIFEST_FORMAT)
    put("version", CONTRACT_MANIFEST_VERSION)
    put("apis", buildJsonArray { apis.forEach { add(it.toJson()) } })
    put("types", buildJsonArray { types.forEach { add(it.toJson()) } })
}

private fun ContractApi.toJson(): JsonObject = buildJsonObject {
    put("api", name)
    put("methods", buildJsonArray { methods.forEach { add(it.toJson()) } })
}

private fun ContractMethod.toJson(): JsonObject = buildJsonObject {
    put("method", method)
    put("route", route)
    put("streaming", streaming)
    put("anonymous", anonymous)
    put("readOnly", readOnly)
    put("idempotent", idempotent)
    put("roles", buildJsonArray { roles.forEach { add(JsonPrimitive(it)) } })
    put("permissions", buildJsonArray { permissions.forEach { add(JsonPrimitive(it)) } })
    put("parameters", buildJsonArray { parameters.forEach { add(it.toJson()) } })
    put("returns", returns.toJson())
    httpMethod?.let { put("httpMethod", it) }
    httpPath?.let { put("httpPath", it) }
    response?.let { put("response", it) }
    if (roleGroups.isNotEmpty()) put("roleGroups", stringGroups(roleGroups))
    if (permissionGroups.isNotEmpty()) put("permissionGroups", stringGroups(permissionGroups))
    apiVersion?.let { put("apiVersion", it) }
    deprecatedSince?.let { put("deprecatedSince", it) }
    deprecatedReplacement?.let { put("deprecatedReplacement", it) }
    if (errorCodes.isNotEmpty()) put("errorCodes", buildJsonArray { errorCodes.forEach { add(JsonPrimitive(it)) } })
}

private fun ContractParameter.toJson(): JsonObject = buildJsonObject {
    put("name", name)
    put("type", type.toJson())
    put("constraints", buildJsonArray { constraints.forEach { add(it.toJson()) } })
    binding?.let { put("binding", it) }
    externalName?.let { put("externalName", it) }
}

private fun ContractField.toJson(): JsonObject = buildJsonObject {
    put("name", name)
    put("type", type.toJson())
    put("default", defaultValue)
    put("constraints", buildJsonArray { constraints.forEach { add(it.toJson()) } })
}

private fun ContractType.toJson(): JsonObject = buildJsonObject {
    put("name", name)
    put("kind", kind)
    when (kind) {
        "class" -> put("fields", buildJsonArray { fields.forEach { add(it.toJson()) } })
        "enum" -> put("enumValues", buildJsonArray { enumValues.forEach { add(JsonPrimitive(it)) } })
        else -> signature?.let { put("signature", it) }
    }
}

private fun ContractTypeRef.toJson(): JsonObject = buildJsonObject {
    put("name", name)
    put("nullable", nullable)
    put("arguments", buildJsonArray { arguments.forEach { add(it.toJson()) } })
    if (raw) put("raw", true)
}

private fun ContractConstraint.toJson(): JsonObject = buildJsonObject {
    put("kind", kind)
    minimum?.let { put("minimum", it) }
    maximum?.let { put("maximum", it) }
    pattern?.let { put("pattern", it) }
}

/** 解析并校验清单；空文件、旧版逐路径描述符和缺字段都给出带来源的诊断。 */
internal fun decodeContractManifest(text: String, origin: String): ContractManifest {
    val root = try {
        Json.parseToJsonElement(text)
    } catch (error: SerializationException) {
        throw IllegalArgumentException("$origin is not valid JSON: ${error.message}", error)
    }
    val obj = root as? JsonObject
        ?: throw IllegalArgumentException("$origin must be a JSON object")
    if ("format" !in obj) {
        if (obj.isEmpty()) throw IllegalArgumentException("$origin is empty")
        if (obj.values.all { it is JsonPrimitive && it.isString }) {
            throw IllegalArgumentException(
                "$origin uses the legacy flat descriptor manifest format; " +
                    "generate a source-level manifest instead (the checker never overwrites a baseline)",
            )
        }
        throw IllegalArgumentException("$origin is not a KoTandem contract manifest: missing \"format\"")
    }
    val format = obj.requiredString("format", origin)
    if (format != CONTRACT_MANIFEST_FORMAT) {
        throw IllegalArgumentException(
            "$origin has unsupported format \"$format\"; expected \"$CONTRACT_MANIFEST_FORMAT\"",
        )
    }
    val version = obj.requiredInt("version", origin)
    if (version != CONTRACT_MANIFEST_VERSION) {
        throw IllegalArgumentException(
            "$origin has unsupported version $version; expected $CONTRACT_MANIFEST_VERSION",
        )
    }
    val apis = obj.requiredArray("apis", origin).mapIndexed { index, element ->
        element.toContractApi("$origin.apis[$index]")
    }
    val types = obj.requiredArray("types", origin).mapIndexed { index, element ->
        element.toContractType("$origin.types[$index]")
    }
    val apiNames = mutableSetOf<String>()
    val routes = mutableSetOf<String>()
    for (api in apis) {
        requireContract(apiNames.add(api.name), "duplicate API ${api.name}")
        for (method in api.methods) requireContract(routes.add(method.route), "duplicate route ${method.route}")
    }
    val typeNames = mutableSetOf<String>()
    for (type in types) requireContract(typeNames.add(type.name), "duplicate type ${type.name}")
    return ContractManifest(apis, types)
}

/** 从文件读取基线或候选清单，保留文件路径以便诊断。 */
internal fun loadContractManifest(file: File, label: String): ContractManifest {
    require(file.isFile) { "$label not found: ${file.path}" }
    val text = file.readText()
    require(text.isNotBlank()) { "$label is empty: ${file.path}" }
    return decodeContractManifest(text, "$label (${file.path})")
}

private fun requireContract(condition: Boolean, message: String) {
    if (!condition) throw IllegalArgumentException("Invalid contract manifest: $message")
}

private fun JsonElement.toContractApi(context: String): ContractApi {
    val obj = objectAt(context)
    val methods = obj.requiredArray("methods", context).mapIndexed { index, element ->
        element.toContractMethod("$context.methods[$index]")
    }
    return ContractApi(obj.requiredString("api", context), methods)
}

private fun JsonElement.toContractMethod(context: String): ContractMethod {
    val obj = objectAt(context)
    val parameters = obj.requiredArray("parameters", context).mapIndexed { index, element ->
        element.toContractParameter("$context.parameters[$index]")
    }
    val roles = obj.requiredArray("roles", context).mapIndexed { index, element ->
        element.stringAt("$context.roles[$index]")
    }
    val permissions = obj.requiredArray("permissions", context).mapIndexed { index, element ->
        element.stringAt("$context.permissions[$index]")
    }
    return ContractMethod(
        method = obj.requiredString("method", context),
        route = obj.requiredString("route", context),
        streaming = obj.requiredBoolean("streaming", context),
        anonymous = obj.requiredBoolean("anonymous", context),
        readOnly = obj.requiredBoolean("readOnly", context),
        idempotent = obj.requiredBoolean("idempotent", context),
        roles = roles,
        permissions = permissions,
        parameters = parameters,
        returns = obj.requiredElement("returns", context).toContractTypeRef("$context.returns"),
        httpMethod = obj.optionalString("httpMethod", context),
        httpPath = obj.optionalString("httpPath", context),
        response = obj.optionalString("response", context),
        roleGroups = obj.optionalStringGroups("roleGroups", context),
        permissionGroups = obj.optionalStringGroups("permissionGroups", context),
        apiVersion = obj.optionalString("apiVersion", context),
        deprecatedSince = obj.optionalString("deprecatedSince", context),
        deprecatedReplacement = obj.optionalString("deprecatedReplacement", context),
        errorCodes = obj.optionalStringList("errorCodes", context),
    )
}

private fun JsonElement.toContractParameter(context: String): ContractParameter {
    val obj = objectAt(context)
    return ContractParameter(
        name = obj.requiredString("name", context),
        type = obj.requiredElement("type", context).toContractTypeRef("$context.type"),
        constraints = obj.requiredArray("constraints", context).mapIndexed { index, element ->
            element.toContractConstraint("$context.constraints[$index]")
        },
        binding = obj.optionalString("binding", context),
        externalName = obj.optionalString("externalName", context),
    )
}

private fun JsonElement.toContractType(context: String): ContractType {
    val obj = objectAt(context)
    val name = obj.requiredString("name", context)
    val kind = obj.requiredString("kind", context)
    return when (kind) {
        "class" -> {
            val fields = obj.requiredArray("fields", context).mapIndexed { index, element ->
                element.toContractField("$context.fields[$index]")
            }
            val names = mutableSetOf<String>()
            for (field in fields) requireContract(names.add(field.name), "duplicate field $name.${field.name}")
            ContractType(name, kind, fields = fields)
        }
        "enum" -> {
            val values = obj.requiredArray("enumValues", context).mapIndexed { index, element ->
                element.stringAt("$context.enumValues[$index]")
            }
            ContractType(name, kind, enumValues = values)
        }
        "signature" -> ContractType(name, kind, signature = obj.requiredString("signature", context))
        else -> throw IllegalArgumentException("$context: unsupported type kind \"$kind\"")
    }
}

private fun JsonElement.toContractField(context: String): ContractField {
    val obj = objectAt(context)
    return ContractField(
        name = obj.requiredString("name", context),
        type = obj.requiredElement("type", context).toContractTypeRef("$context.type"),
        defaultValue = obj.requiredBoolean("default", context),
        constraints = obj.requiredArray("constraints", context).mapIndexed { index, element ->
            element.toContractConstraint("$context.constraints[$index]")
        },
    )
}

private fun JsonElement.toContractTypeRef(context: String): ContractTypeRef {
    val obj = objectAt(context)
    val name = obj.requiredString("name", context)
    val raw = obj.optionalBoolean("raw", context) ?: false
    if (raw) {
        val arguments = obj.requiredArray("arguments", context)
        requireContract(arguments.isEmpty(), "$context: raw type must not have arguments")
        requireContract(!(obj.optionalBoolean("nullable", context) ?: false), "$context: raw type must not be nullable")
        return ContractTypeRef(name, raw = true)
    }
    return ContractTypeRef(
        name = name,
        nullable = obj.optionalBoolean("nullable", context) ?: false,
        arguments = obj.requiredArray("arguments", context).mapIndexed { index, element ->
            element.toContractTypeRef("$context.arguments[$index]")
        },
    )
}

private fun JsonElement.toContractConstraint(context: String): ContractConstraint {
    val obj = objectAt(context)
    val kind = obj.requiredString("kind", context)
    requireContract(kind in constraintKinds, "$context: unknown constraint kind \"$kind\"")
    return when (kind) {
        "length", "size", "range" -> {
            val minimum = obj.requiredLong("minimum", context)
            val maximum = obj.requiredLong("maximum", context)
            requireContract(minimum <= maximum, "$context: minimum must not exceed maximum")
            ContractConstraint(kind, minimum = minimum, maximum = maximum)
        }
        "matches" -> ContractConstraint(kind, pattern = obj.requiredString("pattern", context))
        else -> ContractConstraint(kind)
    }
}

private fun JsonElement.objectAt(context: String): JsonObject =
    this as? JsonObject ?: throw IllegalArgumentException("$context: expected a JSON object")

private fun JsonElement.stringAt(context: String): String {
    val primitive = this as? JsonPrimitive
    if (primitive == null || !primitive.isString) {
        throw IllegalArgumentException("$context: expected a string")
    }
    return primitive.content
}

private fun JsonObject.requiredElement(key: String, context: String): JsonElement =
    this[key] ?: throw IllegalArgumentException("$context: missing \"$key\"")

private fun JsonObject.requiredString(key: String, context: String): String =
    requiredElement(key, context).stringAt("$context.$key")

private fun JsonObject.requiredInt(key: String, context: String): Int {
    val primitive = this[key] as? JsonPrimitive
        ?: throw IllegalArgumentException("$context: missing \"$key\"")
    return primitive.intOrNull ?: throw IllegalArgumentException("$context: \"$key\" must be an integer")
}

private fun JsonObject.requiredLong(key: String, context: String): Long {
    val primitive = this[key] as? JsonPrimitive
        ?: throw IllegalArgumentException("$context: missing \"$key\"")
    return primitive.longOrNull ?: throw IllegalArgumentException("$context: \"$key\" must be an integer")
}

private fun JsonObject.requiredBoolean(key: String, context: String): Boolean {
    val primitive = this[key] as? JsonPrimitive
        ?: throw IllegalArgumentException("$context: missing \"$key\"")
    return primitive.booleanOrNull ?: throw IllegalArgumentException("$context: \"$key\" must be a boolean")
}

private fun JsonObject.optionalBoolean(key: String, context: String): Boolean? {
    val element = this[key] ?: return null
    val primitive = element as? JsonPrimitive
        ?: throw IllegalArgumentException("$context: \"$key\" must be a boolean")
    return primitive.booleanOrNull ?: throw IllegalArgumentException("$context: \"$key\" must be a boolean")
}

private fun JsonObject.optionalString(key: String, context: String): String? =
    this[key]?.stringAt("$context.$key")

private fun JsonObject.optionalStringList(key: String, context: String): List<String> {
    val value = this[key] ?: return emptyList()
    val items = value as? JsonArray ?: throw IllegalArgumentException("$context: \"$key\" must be an array")
    return items.mapIndexed { index, element -> element.stringAt("$context.$key[$index]") }
}

private fun JsonObject.optionalStringGroups(key: String, context: String): List<List<String>> {
    val value = this[key] ?: return emptyList()
    val groups = value as? JsonArray ?: throw IllegalArgumentException("$context: \"$key\" must be an array")
    return groups.mapIndexed { index, element ->
        val group = element as? JsonArray
            ?: throw IllegalArgumentException("$context.$key[$index]: expected an array")
        group.mapIndexed { position, item -> item.stringAt("$context.$key[$index][$position]") }
    }
}

private fun stringGroups(groups: List<List<String>>): JsonArray = buildJsonArray {
    for (group in groups) add(buildJsonArray { group.forEach { add(JsonPrimitive(it)) } })
}

private fun JsonObject.requiredArray(key: String, context: String): JsonArray =
    this[key] as? JsonArray ?: throw IllegalArgumentException("$context: missing array \"$key\"")

/** 比较两份清单并返回稳定顺序的差异说明；空结果表示兼容。 */
internal fun compareContractManifests(previous: ContractManifest, current: ContractManifest): List<String> = buildList {
    val previousMethods = previous.apis.flatMap { api -> api.methods.map { api to it } }
    val currentMethods = current.apis.flatMap { api -> api.methods.map { it.route to it } }.toMap()
    for ((_, method) in previousMethods) {
        compareMethod(method, currentMethods[method.route], ::add)
    }
    compareTypes(previous, current, ::add)
}

private fun compareMethod(previous: ContractMethod, current: ContractMethod?, report: (String) -> Unit) {
    val route = previous.route
    if (current == null) {
        report("route $route: removed")
        return
    }
    if (previous.streaming != current.streaming) {
        report("route $route: streaming changed ${previous.streaming} -> ${current.streaming}")
    }
    if (previous.anonymous != current.anonymous) {
        report("route $route: access changed ${access(previous)} -> ${access(current)}")
    }
    if (previous.readOnly != current.readOnly) {
        report("route $route: readOnly changed ${previous.readOnly} -> ${current.readOnly}")
    }
    if (previous.idempotent != current.idempotent) {
        report("route $route: idempotent changed ${previous.idempotent} -> ${current.idempotent}")
    }
    if (previous.roles.sorted() != current.roles.sorted()) {
        report("route $route: roles changed ${previous.roles.sorted()} -> ${current.roles.sorted()}")
    }
    if (previous.permissions.sorted() != current.permissions.sorted()) {
        report("route $route: permissions changed ${previous.permissions.sorted()} -> ${current.permissions.sorted()}")
    }
    if (previous.httpMethod != current.httpMethod) {
        report("route $route: HTTP method changed ${previous.httpMethod} -> ${current.httpMethod}")
    }
    if (previous.httpPath != current.httpPath) {
        report("route $route: HTTP path changed ${previous.httpPath} -> ${current.httpPath}")
    }
    if (previous.response != current.response) {
        report("route $route: response format changed ${previous.response} -> ${current.response}")
    }
    if (previous.roleGroups != current.roleGroups) {
        report("route $route: role groups changed ${previous.roleGroups} -> ${current.roleGroups}")
    }
    if (previous.permissionGroups != current.permissionGroups) {
        report("route $route: permission groups changed ${previous.permissionGroups} -> ${current.permissionGroups}")
    }
    if (previous.apiVersion != current.apiVersion) {
        report("route $route: API version changed ${previous.apiVersion} -> ${current.apiVersion}")
    }
    if (previous.deprecatedSince != current.deprecatedSince ||
        previous.deprecatedReplacement != current.deprecatedReplacement
    ) {
        report(
            "route $route: deprecation changed " +
                "${previous.deprecatedSince}/${previous.deprecatedReplacement} -> " +
                "${current.deprecatedSince}/${current.deprecatedReplacement}",
        )
    }
    if (previous.errorCodes.sorted() != current.errorCodes.sorted()) {
        report("route $route: error codes changed ${previous.errorCodes.sorted()} -> ${current.errorCodes.sorted()}")
    }
    compareParameters(route, previous.parameters, current.parameters, report)
    if (previous.returns != current.returns) {
        report("route $route: return type changed ${previous.returns.render()} -> ${current.returns.render()}")
    }
}

private fun access(method: ContractMethod): String = if (method.anonymous) "anonymous" else "authenticated"

private fun compareParameters(
    route: String,
    previous: List<ContractParameter>,
    current: List<ContractParameter>,
    report: (String) -> Unit,
) {
    val common = minOf(previous.size, current.size)
    for (index in 0 until common) {
        val before = previous[index]
        val after = current[index]
        val where = "route $route: parameter #${index + 1}"
        if (before.name != after.name) report("$where renamed ${before.name} -> ${after.name}")
        if (before.type != after.type) {
            report("$where '${after.name}' type changed ${before.type.render()} -> ${after.type.render()}")
        }
        if (before.constraints.sortedConstraints() != after.constraints.sortedConstraints()) {
            report(
                "$where '${after.name}' validation constraints changed " +
                    "${renderConstraints(before.constraints)} -> ${renderConstraints(after.constraints)}",
            )
        }
        if (before.binding != after.binding) {
            report("$where '${after.name}' binding changed ${before.binding} -> ${after.binding}")
        }
        if (before.externalName != after.externalName) {
            report("$where '${after.name}' external name changed ${before.externalName} -> ${after.externalName}")
        }
    }
    for (index in common until previous.size) report("route $route: parameter '${previous[index].name}' removed")
    for (index in common until current.size) report("route $route: parameter '${current[index].name}' added")
}

private fun compareTypes(previous: ContractManifest, current: ContractManifest, report: (String) -> Unit) {
    val currentTypes = current.types.associateBy { it.name }
    val inputs = inputReachable(previous) + inputReachable(current)
    val outputs = outputReachable(previous) + outputReachable(current)
    for (type in previous.types.sortedBy { it.name }) {
        val after = currentTypes[type.name]
        if (after == null) {
            report("type ${type.name}: removed")
            continue
        }
        if (type.kind != after.kind) {
            report("type ${type.name}: kind changed ${type.kind} -> ${after.kind}")
            continue
        }
        when (type.kind) {
            "signature" -> if (type.signature != after.signature) {
                report("type ${type.name}: signature changed ${type.signature} -> ${after.signature}")
            }
            "enum" -> if (type.enumValues.sorted() != after.enumValues.sorted()) {
                report("type ${type.name}: enum values changed ${type.enumValues} -> ${after.enumValues}")
            }
            "class" -> compareFields(type, after, inputs, outputs, report)
        }
    }
}

private fun compareFields(
    previous: ContractType,
    current: ContractType,
    inputs: Set<String>,
    outputs: Set<String>,
    report: (String) -> Unit,
) {
    val currentFields = current.fields.associateBy { it.name }
    val previousNames = previous.fields.map { it.name }.toSet()
    for (field in previous.fields.sortedBy { it.name }) {
        val after = currentFields[field.name]
        if (after == null) {
            report("type ${previous.name}: field '${field.name}' removed")
            continue
        }
        if (field.type != after.type) {
            report(
                "type ${previous.name}: field '${field.name}' type changed " +
                    "${field.type.render()} -> ${after.type.render()}",
            )
        }
        if (field.defaultValue != after.defaultValue) {
            report(
                "type ${previous.name}: field '${field.name}' default flag changed " +
                    "${field.defaultValue} -> ${after.defaultValue}",
            )
        }
        if (field.constraints.sortedConstraints() != after.constraints.sortedConstraints()) {
            report(
                "type ${previous.name}: field '${field.name}' validation constraints changed " +
                    "${renderConstraints(field.constraints)} -> ${renderConstraints(after.constraints)}",
            )
        }
    }
    for (field in current.fields.sortedBy { it.name }) {
        if (field.name in previousNames) continue
        when {
            previous.name in inputs -> report(
                "type ${previous.name}: field '${field.name}' added to an input structure; " +
                    "strict request decoding rejects new fields",
            )
            previous.name !in outputs -> report(
                "type ${previous.name}: field '${field.name}' added to a structure " +
                    "that is not reachable from a response",
            )
            !field.defaultValue -> report(
                "type ${previous.name}: field '${field.name}' added to an output structure " +
                    "without a default value",
            )
        }
    }
}

private fun renderConstraints(constraints: List<ContractConstraint>): String =
    constraints.sortedConstraints().joinToString(prefix = "[", postfix = "]") { constraint ->
        buildString {
            append(constraint.kind)
            constraint.minimum?.let { append(" min=").append(it) }
            constraint.maximum?.let { append(" max=").append(it) }
            constraint.pattern?.let { append(" pattern=").append(it) }
        }
    }

private fun inputReachable(manifest: ContractManifest): Set<String> = reachableTypes(
    manifest,
    manifest.apis.flatMap { api -> api.methods.flatMap { method -> method.parameters.map { it.type } } },
)

private fun outputReachable(manifest: ContractManifest): Set<String> = reachableTypes(
    manifest,
    manifest.apis.flatMap { api -> api.methods.map { it.returns } },
)

/** 从给定根类型出发按名称遍历类型表，raw 引用无法解析时不猜测其结构。 */
private fun reachableTypes(manifest: ContractManifest, roots: List<ContractTypeRef>): Set<String> {
    val types = manifest.types.associateBy { it.name }
    val result = linkedSetOf<String>()
    fun visit(reference: ContractTypeRef) {
        if (reference.raw) return
        for (argument in reference.arguments) visit(argument)
        val type = types[reference.name] ?: return
        if (!result.add(reference.name)) return
        for (field in type.fields) visit(field.type)
    }
    for (root in roots) visit(root)
    return result
}
