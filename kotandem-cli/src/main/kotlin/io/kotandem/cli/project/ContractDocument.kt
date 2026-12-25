package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Project Name: KoTandem
 * Class Name: ContractDocument
 * Description: 保存已读取并完成严格校验的契约清单及其来源路径。
 */
internal data class ContractDocument(
    val manifest: ContractManifest,
    val origin: String,
    val path: Path,
)

private val identifierPattern = Regex("[A-Za-z_][A-Za-z0-9_]*")
private val qualifiedNamePattern = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")
private val rpcRoutePattern = Regex("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*")
private val httpSegmentPattern = Regex("[A-Za-z0-9._~-]+")
private val httpPlaceholderSegmentPattern = Regex("\\{([A-Za-z][A-Za-z0-9_]*)}")
private val businessErrorCodePattern = Regex("[a-z][a-z0-9_]{0,63}")
private val httpMethodNames = setOf("GET", "POST", "PUT", "PATCH", "DELETE")

private val builtinTypeArities = mapOf(
    "kotlin.String" to 0,
    "kotlin.Boolean" to 0,
    "kotlin.Char" to 0,
    "kotlin.Byte" to 0,
    "kotlin.Short" to 0,
    "kotlin.Int" to 0,
    "kotlin.Long" to 0,
    "kotlin.Float" to 0,
    "kotlin.Double" to 0,
    "kotlin.Unit" to 0,
    "kotlin.ByteArray" to 0,
    "kotlin.collections.List" to 1,
    "kotlin.collections.Set" to 1,
    "kotlin.collections.Map" to 2,
)

/** 读取并严格校验清单；只回显清单路径、JSON 路径和结构原因，不回显字段值。 */
internal fun loadContractDocument(start: Path, explicit: String?): ContractDocument {
    val (path, display) = resolveContractPath(start, explicit)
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
    val document = ContractDocument(manifest, display, path.toAbsolutePath().normalize())
    validateContractDocument(document)
    return document
}

/** 校验版本 1 清单的名称、重复项、策略组合、HTTP 路径与递归类型引用。 */
internal fun validateContractDocument(document: ContractDocument) {
    val manifest = document.manifest
    val origin = document.origin
    val declared = linkedMapOf<String, ContractType>()
    for ((index, type) in manifest.types.withIndex()) {
        val context = "types[$index]"
        if (!qualifiedNamePattern.matches(type.name)) {
            contractError(origin, "$context.name", "expected a qualified type name")
        }
        if (declared.put(type.name, type) != null) {
            contractError(origin, "$context.name", "duplicate type name")
        }
        when (type.kind) {
            "class" -> {
                val fields = mutableSetOf<String>()
                for ((fieldIndex, field) in type.fields.withIndex()) {
                    val fieldContext = "$context.fields[$fieldIndex]"
                    if (!identifierPattern.matches(field.name)) {
                        contractError(origin, "$fieldContext.name", "field name is not an ASCII identifier")
                    }
                    if (!fields.add(field.name)) {
                        contractError(origin, "$fieldContext.name", "duplicate field name")
                    }
                    validateConstraints(field.constraints, "$fieldContext.constraints", origin)
                }
            }
            "enum" -> {
                if (type.enumValues.isEmpty()) {
                    contractError(origin, context, "enum type requires at least one value")
                }
                val values = mutableSetOf<String>()
                for ((valueIndex, value) in type.enumValues.withIndex()) {
                    val valueContext = "$context.enumValues[$valueIndex]"
                    if (value.isEmpty()) contractError(origin, valueContext, "enum value is empty")
                    if (value.any { it.isISOControl() }) {
                        contractError(origin, valueContext, "enum value contains control characters")
                    }
                    if (!values.add(value)) contractError(origin, valueContext, "duplicate enum value")
                }
            }
            "signature" -> if (type.signature.isNullOrBlank()) {
                contractError(origin, "$context.signature", "signature type requires a non-blank signature")
            }
            else -> contractError(origin, "$context.kind", "unsupported type kind")
        }
    }
    for ((index, type) in manifest.types.withIndex()) {
        if (type.kind != "class") continue
        for ((fieldIndex, field) in type.fields.withIndex()) {
            checkTypeReferences(field.type, "types[$index].fields[$fieldIndex].type", declared, origin)
        }
    }
    val apiNames = mutableSetOf<String>()
    val routes = mutableSetOf<String>()
    val operations = mutableSetOf<String>()
    for ((apiIndex, api) in manifest.apis.withIndex()) {
        val apiContext = "apis[$apiIndex]"
        if (!qualifiedNamePattern.matches(api.name)) {
            contractError(origin, "$apiContext.api", "expected a qualified API name")
        }
        if (!apiNames.add(api.name)) contractError(origin, "$apiContext.api", "duplicate API name")
        val methodNames = mutableSetOf<String>()
        for ((methodIndex, method) in api.methods.withIndex()) {
            val context = "$apiContext.methods[$methodIndex]"
            if (!identifierPattern.matches(method.method)) {
                contractError(origin, "$context.method", "method name is not an ASCII identifier")
            }
            if (!methodNames.add(method.method)) {
                contractError(origin, "$context.method", "duplicate method name within an API")
            }
            if (!rpcRoutePattern.matches(method.route) || method.route.length > 128) {
                contractError(origin, "$context.route", "route must be a lowercase dotted identifier of at most 128 characters")
            }
            if (!routes.add(method.route)) contractError(origin, "$context.route", "duplicate route")
            val parameterNames = mutableSetOf<String>()
            for ((parameterIndex, parameter) in method.parameters.withIndex()) {
                val parameterContext = "$context.parameters[$parameterIndex]"
                if (!identifierPattern.matches(parameter.name)) {
                    contractError(origin, "$parameterContext.name", "parameter name is not an ASCII identifier")
                }
                if (!parameterNames.add(parameter.name)) {
                    contractError(origin, "$parameterContext.name", "duplicate parameter name")
                }
                validateConstraints(parameter.constraints, "$parameterContext.constraints", origin)
                checkTypeReferences(parameter.type, "$parameterContext.type", declared, origin)
            }
            checkTypeReferences(method.returns, "$context.returns", declared, origin)
            val seenErrors = mutableSetOf<String>()
            for ((errorIndex, code) in method.errorCodes.withIndex()) {
                val errorContext = "$context.errorCodes[$errorIndex]"
                if (!businessErrorCodePattern.matches(code)) {
                    contractError(origin, errorContext, "business error code must match [a-z][a-z0-9_]{0,63}")
                }
                if (!seenErrors.add(code)) {
                    contractError(origin, errorContext, "duplicate business error code")
                }
            }
            validateHttpMetadata(method, context, origin)
            val verb = method.httpMethod?.uppercase() ?: "POST"
            val path = method.httpPath ?: "/rpc/${method.route}"
            if (!operations.add("$verb $path")) {
                contractError(origin, context, "duplicate HTTP operation")
            }
        }
    }
}

/** 将清单中的 binding 前缀归一为 path、query 或 body；未知值返回 null。 */
internal fun contractBindingKind(value: String): String? {
    val name = value.substringBefore(':').trim().lowercase()
    return if (name == "path" || name == "query" || name == "body") name else null
}

/** 抽取已校验 HTTP 路径中的模板占位符，保持出现顺序。 */
internal fun httpPlaceholders(path: String): List<String> =
    httpPlaceholderSegmentPattern.findAll(path).map { it.groupValues[1] }.toList()

private fun validateHttpMetadata(method: ContractMethod, context: String, origin: String) {
    val httpMethod = method.httpMethod
    val httpPath = method.httpPath
    if (httpMethod == null && httpPath == null) {
        for ((index, parameter) in method.parameters.withIndex()) {
            if (parameter.binding != null) {
                contractError(origin, "$context.parameters[$index].binding", "parameter binding requires an HTTP route")
            }
        }
        return
    }
    if (httpMethod == null) contractError(origin, "$context.httpMethod", "httpMethod is required with httpPath")
    if (httpPath == null) contractError(origin, "$context.httpPath", "httpPath is required with httpMethod")
    if (httpMethod.uppercase() !in httpMethodNames) {
        contractError(origin, "$context.httpMethod", "unsupported HTTP method")
    }
    httpPathProblem(httpPath)?.let { contractError(origin, "$context.httpPath", it) }
    val bindings = method.parameters.mapIndexed { index, parameter ->
        parameter.binding?.let { value ->
            contractBindingKind(value) ?: contractError(
                origin,
                "$context.parameters[$index].binding",
                "unsupported parameter binding",
            )
        }
    }
    if (bindings.none { it != null }) return
    if (bindings.any { it == null }) {
        contractError(origin, "$context.parameters", "HTTP parameters must all declare a binding or none")
    }
    if (bindings.count { it == "body" } > 1) {
        contractError(origin, "$context.parameters", "only one HTTP body parameter is allowed")
    }
    if (bindings.count { it == "path" } != httpPlaceholders(httpPath).size) {
        contractError(origin, "$context.httpPath", "path placeholders must match path-bound parameters")
    }
}

private fun httpPathProblem(path: String): String? {
    if (path.length > 1024) return "HTTP path is too long"
    if (!path.startsWith("/")) return "HTTP path must start with /"
    if (path.any { it.isISOControl() || it.isWhitespace() || it in "?#\\%\"'`<>" }) {
        return "HTTP path contains unsupported characters"
    }
    if (path == "/") return null
    val placeholders = mutableSetOf<String>()
    for (segment in path.removePrefix("/").split('/')) {
        if (segment.isEmpty()) return "HTTP path contains an empty segment"
        val placeholder = httpPlaceholderSegmentPattern.matchEntire(segment)
        if (placeholder != null) {
            if (!placeholders.add(placeholder.groupValues[1])) return "HTTP path contains duplicate placeholders"
            continue
        }
        if (!httpSegmentPattern.matches(segment) || segment == "." || segment == "..") {
            return "HTTP path contains an unsupported segment"
        }
    }
    return null
}

private fun validateConstraints(constraints: List<ContractConstraint>, context: String, origin: String) {
    for ((index, constraint) in constraints.withIndex()) {
        val minimum = constraint.minimum
        val maximum = constraint.maximum
        if (minimum != null && maximum != null && minimum > maximum) {
            contractError(origin, "$context[$index]", "minimum must not exceed maximum")
        }
    }
}

private fun checkTypeReferences(
    reference: ContractTypeRef,
    context: String,
    declared: Map<String, ContractType>,
    origin: String,
) {
    val pending = ArrayDeque<Pair<ContractTypeRef, String>>()
    pending.addLast(reference to context)
    while (pending.isNotEmpty()) {
        val (current, currentContext) = pending.removeLast()
        if (current.name.isEmpty()) contractError(origin, "$currentContext.name", "missing type name")
        if (current.raw) {
            if (current.arguments.isNotEmpty()) {
                contractError(origin, "$currentContext.arguments", "raw type must not have arguments")
            }
            if (current.nullable) contractError(origin, "$currentContext.nullable", "raw type must not be nullable")
            continue
        }
        val arity = builtinTypeArities[current.name]
        if (arity != null) {
            if (current.arguments.size != arity) {
                contractError(origin, "$currentContext.arguments", "expected $arity type argument(s)")
            }
        } else {
            val type = declared[current.name] ?: contractError(origin, "$currentContext.name", "unknown type reference")
            if (type.kind != "signature" && current.arguments.isNotEmpty()) {
                contractError(origin, "$currentContext.arguments", "type does not accept arguments")
            }
        }
        current.arguments.forEachIndexed { index, argument ->
            pending.addLast(argument to "$currentContext.arguments[$index]")
        }
    }
}

private fun contractError(origin: String, context: String, detail: String): Nothing =
    throw CliRuntimeException("Invalid contract manifest in $origin: $context: $detail")
