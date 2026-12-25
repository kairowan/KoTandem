package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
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

/** contract.json 中一个可调用的 RPC 方法及其策略、参数、返回类型和校验约束。 */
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

/** 一个源级 RPC 接口及其按路由排列的方法。 */
internal data class ContractApi(val name: String, val methods: List<ContractMethod>)

/** 一个方法参数的声明顺序、名称、类型与校验约束。 */
internal data class ContractParameter(
    val name: String,
    val type: ContractTypeRef,
    val constraints: List<ContractConstraint>,
    val binding: String? = null,
    val externalName: String? = null,
)

/** 一个 DTO 字段的序列化名、类型、默认值标记与校验约束。 */
internal data class ContractField(
    val name: String,
    val type: ContractTypeRef,
    val defaultValue: Boolean,
    val constraints: List<ContractConstraint>,
)

/** 可解析类型引用，保留可空性、泛型参数与 raw 兜底签名。 */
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

/** 单个校验注解的稳定编码及可选边界或正则。 */
internal data class ContractConstraint(
    val kind: String,
    val minimum: Long? = null,
    val maximum: Long? = null,
    val pattern: String? = null,
) {
    /** 以稳定的约束种类和属性渲染，保留 kind 原始名称。 */
    fun render(): String {
        val parts = mutableListOf<String>()
        minimum?.let { parts.add("min=$it") }
        maximum?.let { parts.add("max=$it") }
        pattern?.let { parts.add("pattern=$it") }
        return if (parts.isEmpty()) kind else "$kind(${parts.joinToString(", ")})"
    }
}

/** 一个被契约引用的类型：class 有字段，enum 有枚举名，其余保留签名文本。 */
internal data class ContractType(
    val name: String,
    val kind: String,
    val fields: List<ContractField> = emptyList(),
    val enumValues: List<String> = emptyList(),
    val signature: String? = null,
)

/** 从 contract.json 解析出的源级契约清单。 */
internal data class ContractManifest(
    val format: String,
    val version: Int,
    val apis: List<ContractApi>,
    val types: List<ContractType>,
)

/** 按路由、API 或方法选中的契约预览及递归可达类型。 */
internal data class ContractSelection(
    val kind: String,
    val value: String,
    val apis: List<ContractApi>,
    val types: List<ContractType>,
)

/** 从 contract.json 预览选中路由或接口；不执行生成器也不连接任何服务。 */
internal fun runInspect(start: Path, command: InspectCommand): Int {
    val (path, display) = resolveContractPath(start, command.contract)
    if (!Files.isRegularFile(path)) throw CliRuntimeException("Contract manifest not found: $display")
    val size = try {
        Files.size(path)
    } catch (_: IOException) {
        throw CliRuntimeException("Cannot read contract manifest: $display")
    }
    if (size > 4_194_304L) throw CliRuntimeException("Contract manifest is larger than 4 MiB: $display")
    val text = try {
        Files.readString(path)
    } catch (_: IOException) {
        throw CliRuntimeException("Cannot read contract manifest: $display")
    }
    val manifest = parseContractManifest(text, display)
    val selection = selectContract(manifest, command.selector, display)
    if (command.json) {
        val payload = buildJsonObject {
            put("format", "kotandem-inspect")
            put("version", 1)
            put("contract", display)
            put(
                "selection",
                buildJsonObject {
                    put("kind", selection.kind)
                    put("value", selection.value)
                },
            )
            put("apis", buildJsonArray { selection.apis.forEach { add(it.toJson()) } })
            put("types", buildJsonArray { selection.types.forEach { add(it.toJson()) } })
        }
        println(encodeCliJson(payload))
    } else {
        println(renderInspect(display, manifest, selection))
    }
    return 0
}

/** 解析并校验 contract.json；错误信息只包含字段路径，不回显不受信任的输入片段。 */
internal fun parseContractManifest(text: String, origin: String): ContractManifest {
    val element = try {
        Json.parseToJsonElement(text)
    } catch (_: SerializationException) {
        throw CliRuntimeException("$origin is not valid JSON")
    } catch (_: IllegalArgumentException) {
        throw CliRuntimeException("$origin is not valid JSON")
    }
    val root = element as? JsonObject
        ?: throw CliRuntimeException("$origin must contain a JSON object")
    val format = root.requiredString("format", origin)
    if (format != "kotandem-contract-manifest") {
        throw CliRuntimeException("$origin has unsupported contract manifest format")
    }
    val version = root.requiredInt("version", origin)
    if (version != 1) {
        throw CliRuntimeException("$origin has unsupported contract manifest version; expected 1")
    }
    val apis = root.requiredArray("apis", origin).mapIndexed { index, item ->
        val context = "$origin.apis[$index]"
        (item as? JsonObject ?: malformed(context, "expected an object")).toContractApi(context)
    }
    val types = root.requiredArray("types", origin).mapIndexed { index, item ->
        val context = "$origin.types[$index]"
        (item as? JsonObject ?: malformed(context, "expected an object")).toContractType(context)
    }
    val routes = mutableSetOf<String>()
    for (api in apis) {
        for (method in api.methods) {
            if (!routes.add(method.route)) throw CliRuntimeException("$origin has a duplicate route")
        }
    }
    return ContractManifest(format, version, apis, types)
}

/** 按 route、API 全名或简单名、唯一方法名解析选择器；歧义与缺失都给出明确失败。 */
internal fun selectContract(manifest: ContractManifest, selector: String, origin: String): ContractSelection {
    val byRoute = manifest.apis.flatMap { api -> api.methods.filter { it.route == selector }.map { api to it } }
    if (byRoute.size == 1) {
        val (api, method) = byRoute.single()
        val methods = listOf(method)
        return ContractSelection("route", selector, listOf(api.copy(methods = methods)), referencedTypes(manifest, methods))
    }
    if (byRoute.size > 1) throw CliRuntimeException("Ambiguous contract route: $selector")
    val byApi = manifest.apis.filter { it.name == selector || it.name.substringAfterLast('.') == selector }
    if (byApi.size == 1) {
        val api = byApi.single()
        return ContractSelection("api", selector, listOf(api), referencedTypes(manifest, api.methods))
    }
    if (byApi.size > 1) {
        throw CliRuntimeException("Ambiguous contract API: $selector matches ${byApi.joinToString { it.name }}")
    }
    val byMethod = manifest.apis.flatMap { api -> api.methods.filter { it.method == selector }.map { api to it } }
    if (byMethod.size == 1) {
        val (api, method) = byMethod.single()
        val methods = listOf(method)
        return ContractSelection("method", selector, listOf(api.copy(methods = methods)), referencedTypes(manifest, methods))
    }
    if (byMethod.size > 1) {
        throw CliRuntimeException(
            "Ambiguous contract method: $selector matches " +
                byMethod.joinToString { (api, method) -> "${api.name}.${method.method}" }
        )
    }
    throw CliRuntimeException("No contract route, API or method matches '$selector' in $origin")
}

private fun referencedTypes(manifest: ContractManifest, methods: List<ContractMethod>): List<ContractType> {
    val byName = manifest.types.associateBy { it.name }
    val selected = linkedSetOf<String>()
    fun visit(reference: ContractTypeRef) {
        for (argument in reference.arguments) visit(argument)
        val type = byName[reference.name] ?: return
        if (!selected.add(type.name)) return
        if (type.kind == "class") for (field in type.fields) visit(field.type)
    }
    for (method in methods) {
        for (parameter in method.parameters) visit(parameter.type)
        visit(method.returns)
    }
    return selected.mapNotNull { byName[it] }.sortedBy { it.name }
}

/** 解析显式契约路径或按工程根目录查找唯一清单，返回路径与用于诊断的显示名。 */
internal fun resolveContractPath(start: Path, explicit: String?): Pair<Path, String> {
    if (explicit != null) {
        val raw = try {
            Path.of(explicit)
        } catch (_: InvalidPathException) {
            throw CliUsageException("Invalid contract path")
        }
        val path = (if (raw.isAbsolute) raw else start.resolve(raw)).normalize()
        return path to explicit
    }
    val root = findProjectRoot(start)
    val preferred = root.resolve("contract").resolve("contract.json")
    if (Files.isRegularFile(preferred)) {
        return preferred to root.relativize(preferred).toString().replace('\\', '/')
    }
    val candidates = mutableListOf<Path>()
    try {
        Files.walk(root, 5).use { paths ->
            val iterator = paths.iterator()
            while (iterator.hasNext()) {
                val path = iterator.next()
                if (path.fileName?.toString() != "contract.json" || !Files.isRegularFile(path)) continue
                val relative = root.relativize(path).toString().replace('\\', '/')
                val segments = relative.split('/')
                if (segments.any { it == "build" || it == "node_modules" || it.startsWith(".") }) continue
                candidates.add(path)
            }
        }
    } catch (_: IOException) {
        // The missing-manifest message below is the stable failure.
    }
    val sorted = candidates.distinct().sortedBy { root.relativize(it).toString() }
    return when (sorted.size) {
        0 -> throw CliRuntimeException("No contract.json found in this project; pass --contract FILE")
        1 -> sorted.single() to root.relativize(sorted.single()).toString().replace('\\', '/')
        else -> throw CliRuntimeException(
            "Multiple contract.json files found; pass --contract FILE: " +
                sorted.joinToString(", ") { root.relativize(it).toString().replace('\\', '/') }
        )
    }
}

private fun renderInspect(origin: String, manifest: ContractManifest, selection: ContractSelection): String = buildString {
    appendLine("Contract: $origin (kotandem-contract-manifest v${manifest.version})")
    appendLine("Selection: ${selection.kind} ${selection.value}")
    for (api in selection.apis) {
        appendLine("API ${api.name}")
        for (method in api.methods) {
            appendLine("  ${method.route} (${method.method})")
            val policy = listOf(
                if (method.anonymous) "anonymous" else "authenticated",
                if (method.readOnly) "readOnly" else "readWrite",
                if (method.idempotent) "idempotent" else "non-idempotent",
                if (method.streaming) "streaming" else "unary",
            ).joinToString(", ")
            appendLine("    policy: $policy")
            appendLine("    roles: ${method.roles.joinToString(", ").ifEmpty { "(none)" }}")
            appendLine("    permissions: ${method.permissions.joinToString(", ").ifEmpty { "(none)" }}")
            if (method.errorCodes.isNotEmpty()) {
                appendLine("    errorCodes: ${method.errorCodes.joinToString(", ")}")
            }
            if (method.parameters.isEmpty()) {
                appendLine("    parameters: (none)")
            } else {
                appendLine("    parameters:")
                for (parameter in method.parameters) {
                    appendLine("      ${parameter.name}: ${parameter.type.render()}")
                    if (parameter.constraints.isEmpty()) {
                        appendLine("        constraint: (none)")
                    } else {
                        for (constraint in parameter.constraints) {
                            appendLine("        constraint: ${constraint.render()}")
                        }
                    }
                }
            }
            appendLine("    returns: ${method.returns.render()}")
        }
    }
    if (selection.types.isNotEmpty()) {
        appendLine("Types:")
        for (type in selection.types) {
            when (type.kind) {
                "class" -> {
                    appendLine("  ${type.name} (class)")
                    if (type.fields.isEmpty()) appendLine("    fields: (none)")
                    for (field in type.fields) {
                        val default = if (field.defaultValue) " (default)" else ""
                        appendLine("    ${field.name}: ${field.type.render()}$default")
                        for (constraint in field.constraints) {
                            appendLine("      constraint: ${constraint.render()}")
                        }
                    }
                }
                "enum" -> appendLine("  ${type.name} (enum): ${type.enumValues.joinToString(", ")}")
                else -> {
                    val signature = type.signature?.let { ": $it" } ?: ""
                    appendLine("  ${type.name} (${type.kind})$signature")
                }
            }
        }
    }
}.trimEnd()

private fun JsonObject.toContractApi(context: String): ContractApi = ContractApi(
    name = requiredString("api", context),
    methods = requiredArray("methods", context).mapIndexed { index, item ->
        val child = "$context.methods[$index]"
        (item as? JsonObject ?: malformed(child, "expected an object")).toContractMethod(child)
    },
)

private fun JsonObject.toContractMethod(context: String): ContractMethod = ContractMethod(
    method = requiredString("method", context),
    route = requiredString("route", context),
    streaming = requiredBoolean("streaming", context),
    anonymous = requiredBoolean("anonymous", context),
    readOnly = requiredBoolean("readOnly", context),
    idempotent = requiredBoolean("idempotent", context),
    roles = stringList("roles", context),
    permissions = stringList("permissions", context),
    parameters = requiredArray("parameters", context).mapIndexed { index, item ->
        val child = "$context.parameters[$index]"
        val obj = item as? JsonObject ?: malformed(child, "expected an object")
        ContractParameter(
            name = obj.requiredString("name", child),
            type = (obj["type"] as? JsonObject ?: malformed("$child.type", "expected an object"))
                .toTypeRef("$child.type"),
            constraints = obj.constraintList("constraints", child),
            binding = obj.optionalString("binding", child),
            externalName = obj.optionalString("externalName", child),
        )
    },
    returns = (this["returns"] as? JsonObject ?: malformed("$context.returns", "expected an object"))
        .toTypeRef("$context.returns"),
    httpMethod = optionalString("httpMethod", context),
    httpPath = optionalString("httpPath", context),
    response = optionalString("response", context),
    roleGroups = optionalStringGroups("roleGroups", context),
    permissionGroups = optionalStringGroups("permissionGroups", context),
    apiVersion = optionalString("apiVersion", context),
    deprecatedSince = optionalString("deprecatedSince", context),
    deprecatedReplacement = optionalString("deprecatedReplacement", context),
    errorCodes = optionalStringList("errorCodes", context),
)

private fun JsonObject.toContractType(context: String): ContractType {
    val name = requiredString("name", context)
    val kind = requiredString("kind", context)
    return when (kind) {
        "class" -> ContractType(
            name = name,
            kind = kind,
            fields = requiredArray("fields", context).mapIndexed { index, item ->
                val child = "$context.fields[$index]"
                val obj = item as? JsonObject ?: malformed(child, "expected an object")
                ContractField(
                    name = obj.requiredString("name", child),
                    type = (obj["type"] as? JsonObject ?: malformed("$child.type", "expected an object"))
                        .toTypeRef("$child.type"),
                    defaultValue = obj.requiredBoolean("default", child),
                    constraints = obj.constraintList("constraints", child),
                )
            },
        )
        "enum" -> ContractType(
            name = name,
            kind = kind,
            enumValues = requiredArray("enumValues", context).mapIndexed { index, item ->
                stringAt(item, "$context.enumValues[$index]")
            },
        )
        "signature" -> ContractType(
            name = name,
            kind = kind,
            signature = requiredString("signature", context),
        )
        else -> malformed(context, "unsupported type kind")
    }
}

private fun JsonObject.toTypeRef(context: String): ContractTypeRef {
    val arguments = requiredArray("arguments", context)
    val raw = optionalBoolean("raw", context) ?: false
    val nullable = optionalBoolean("nullable", context) ?: false
    if (raw) {
        if (arguments.isNotEmpty()) malformed("$context.arguments", "raw type must not have arguments")
        if (nullable) malformed("$context.nullable", "raw type must not be nullable")
    }
    return ContractTypeRef(
        name = requiredString("name", context),
        nullable = nullable,
        arguments = arguments.mapIndexed { index, item ->
            val child = "$context.arguments[$index]"
            (item as? JsonObject ?: malformed(child, "expected an object")).toTypeRef(child)
        },
        raw = raw,
    )
}

private fun JsonObject.constraintList(key: String, context: String): List<ContractConstraint> =
    requiredArray(key, context).mapIndexed { index, item ->
        val child = "$context.$key[$index]"
        val obj = item as? JsonObject ?: malformed(child, "expected an object")
        ContractConstraint(
            kind = obj.requiredString("kind", child),
            minimum = obj.optionalLong("minimum", child),
            maximum = obj.optionalLong("maximum", child),
            pattern = obj.optionalString("pattern", child),
        )
    }

private fun JsonObject.requiredString(key: String, context: String): String =
    optionalString(key, context) ?: malformed("$context.$key", "missing string")

private fun JsonObject.optionalString(key: String, context: String): String? {
    val element = this[key] ?: return null
    val primitive = element as? JsonPrimitive
        ?: malformed("$context.$key", "expected a string")
    if (!primitive.isString) malformed("$context.$key", "expected a string")
    return primitive.content
}

private fun JsonObject.requiredBoolean(key: String, context: String): Boolean =
    optionalBoolean(key, context) ?: malformed("$context.$key", "missing boolean")

private fun JsonObject.optionalBoolean(key: String, context: String): Boolean? {
    val element = this[key] ?: return null
    val primitive = element as? JsonPrimitive ?: malformed("$context.$key", "expected a boolean")
    return primitive.booleanOrNull ?: malformed("$context.$key", "expected a boolean")
}

private fun JsonObject.requiredInt(key: String, context: String): Int {
    val element = this[key] ?: malformed("$context.$key", "missing integer")
    val primitive = element as? JsonPrimitive ?: malformed("$context.$key", "expected an integer")
    return primitive.intOrNull ?: malformed("$context.$key", "expected an integer")
}

private fun JsonObject.optionalLong(key: String, context: String): Long? {
    val element = this[key] ?: return null
    val primitive = element as? JsonPrimitive ?: malformed("$context.$key", "expected an integer")
    return primitive.longOrNull ?: malformed("$context.$key", "expected an integer")
}

private fun JsonObject.requiredArray(key: String, context: String): JsonArray {
    val element = this[key] ?: malformed("$context.$key", "missing array")
    return element as? JsonArray ?: malformed("$context.$key", "expected an array")
}

private fun JsonObject.stringList(key: String, context: String): List<String> =
    requiredArray(key, context).mapIndexed { index, item -> stringAt(item, "$context.$key[$index]") }

private fun JsonObject.optionalStringList(key: String, context: String): List<String> {
    val element = this[key] ?: return emptyList()
    val items = element as? JsonArray ?: malformed("$context.$key", "expected an array")
    return items.mapIndexed { index, item -> stringAt(item, "$context.$key[$index]") }
}

private fun JsonObject.optionalStringGroups(key: String, context: String): List<List<String>> {
    val element = this[key] ?: return emptyList()
    val groups = element as? JsonArray ?: malformed("$context.$key", "expected an array")
    return groups.mapIndexed { index, group ->
        val items = group as? JsonArray ?: malformed("$context.$key[$index]", "expected an array")
        items.mapIndexed { position, item -> stringAt(item, "$context.$key[$index][$position]") }
    }
}

private fun stringAt(element: JsonElement, context: String): String {
    val primitive = element as? JsonPrimitive ?: malformed(context, "expected a string")
    if (!primitive.isString) malformed(context, "expected a string")
    return primitive.content
}

private fun malformed(context: String, detail: String): Nothing =
    throw CliRuntimeException("Invalid contract manifest: $context: $detail")

private fun ContractConstraint.toJson(): JsonObject = buildJsonObject {
    put("kind", kind)
    minimum?.let { put("minimum", it) }
    maximum?.let { put("maximum", it) }
    pattern?.let { put("pattern", it) }
}

private fun ContractTypeRef.toJson(): JsonObject = buildJsonObject {
    put("name", name)
    put("nullable", nullable)
    put("arguments", buildJsonArray { arguments.forEach { add(it.toJson()) } })
    if (raw) put("raw", true)
}

private fun ContractParameter.toJson(): JsonObject = buildJsonObject {
    put("name", name)
    put("type", type.toJson())
    put("constraints", buildJsonArray { constraints.forEach { add(it.toJson()) } })
}

private fun ContractField.toJson(): JsonObject = buildJsonObject {
    put("name", name)
    put("type", type.toJson())
    put("default", defaultValue)
    put("constraints", buildJsonArray { constraints.forEach { add(it.toJson()) } })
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
    if (errorCodes.isNotEmpty()) put("errorCodes", buildJsonArray { errorCodes.forEach { add(JsonPrimitive(it)) } })
}

private fun ContractApi.toJson(): JsonObject = buildJsonObject {
    put("api", name)
    put("methods", buildJsonArray { methods.forEach { add(it.toJson()) } })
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
