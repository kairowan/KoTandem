package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlinx.serialization.json.JsonPrimitive

/** 一次 SDK 生成中分配的类型名、客户端接口名、工厂名和请求类型名。 */
internal data class SdkNames(
    val types: Map<String, String>,
    val clients: Map<String, String>,
    val factories: Map<String, String>,
    val requests: Map<String, String>,
)

/** 在固定保留名之外按输入顺序分配唯一名称，重复输入通过固定后缀区分。 */
private class SdkNameAllocator {
    private val used = sdkReservedNames.toMutableSet()

    fun allocate(preferred: String, fallback: String): String {
        var candidate = if (preferred in used) fallback else preferred
        if (candidate in used) {
            val base = candidate
            var index = 2
            while ("${base}_$index" in used) index++
            candidate = "${base}_$index"
        }
        used.add(candidate)
        return candidate
    }
}

private val sdkReservedNames = setOf(
    "RpcRoute", "KotandemTransport", "KotandemCallOptions", "KotandemUnknownValue",
    "KotandemFetchTransportOptions", "KotandemReconnectOptions", "KotandemFrameworkErrorCode", "KotandemBusinessErrorCodes",
    "KotandemBusinessErrorCode", "KotandemErrorCode", "KotandemHttpError",
    "isKotandemError", "createKoTandemFetchTransport",
    "String", "Number", "Boolean", "Array", "ReadonlyArray", "Record", "Promise", "AsyncIterable",
    "Error", "Date", "Object", "Function", "Symbol", "RegExp", "JSON", "Math", "BigInt", "Map", "Set",
    "AbortSignal",
    "Uint8Array", "Partial", "Required", "Readonly", "Pick", "Omit", "Exclude", "Extract",
    "NonNullable", "ReturnType", "Parameters", "Awaited",
    "Int", "Int8", "Int16", "Int32", "Int64", "UInt8", "UInt16", "UInt32", "UInt64",
    "Float", "Double", "Bool", "Void", "Any", "AnyObject", "Self", "Type", "Never", "Character",
    "Substring", "Data", "URL", "UUID", "Decimal", "Task", "Sequence", "Collection", "Range",
    "ClosedRange", "Codable", "Encodable", "Decodable", "Equatable", "Hashable", "Sendable",
    "AsyncThrowingStream", "AsyncStream", "Result",
    "KotandemSDKError", "KotandemErrorCode", "KotandemBusinessErrorCode", "KotandemFieldViolation", "KotandemRawError", "KotandemStandardEnvelope",
    "KotandemDeliveryEnvelope", "KotandemRouteInfo", "KotandemURLSessionTransportOptions",
    "KotandemURLSessionTransport", "KotandemClient", "KotandemValue",
)

private val tsReservedWords = setOf(
    "abstract", "any", "as", "asserts", "async", "await", "boolean", "break", "case", "catch",
    "class", "const", "constructor", "continue", "debugger", "declare", "default", "delete", "do",
    "else", "enum", "export", "extends", "false", "finally", "for", "from", "function", "get", "if",
    "implements", "import", "in", "infer", "instanceof", "interface", "is", "keyof", "let", "module",
    "namespace", "never", "new", "null", "number", "object", "of", "package", "private", "protected",
    "public", "readonly", "require", "return", "set", "static", "string", "super", "switch", "symbol",
    "this", "throw", "true", "try", "type", "typeof", "undefined", "unique", "unknown", "var", "void",
    "while", "with", "yield",
)

private val swiftReservedWords = setOf(
    "associatedtype", "class", "deinit", "enum", "extension", "fileprivate", "func", "import", "init",
    "inout", "internal", "let", "open", "operator", "private", "precedencegroup", "protocol", "public",
    "rethrows", "static", "struct", "subscript", "typealias", "var", "break", "case", "catch",
    "continue", "default", "defer", "do", "else", "fallthrough", "for", "guard", "if", "in", "repeat",
    "return", "throw", "switch", "where", "while", "as", "false", "is", "nil", "super", "self", "Self",
    "throws", "true", "try", "await", "async", "some", "any", "actor", "borrowing", "consuming", "didSet",
    "get", "set", "willSet", "convenience", "dynamic", "final", "indirect", "lazy", "mutating",
    "nonmutating", "optional", "override", "required", "unowned", "weak", "Type", "Protocol", "macro",
    "package", "description", "debugDescription", "hashValue", "rawValue", "CodingKeys", "allCases",
)

private val asciiIdentifierPattern = Regex("[A-Za-z_][A-Za-z0-9_]*")

/** 生成 TypeScript 或 Swift 骨架；禁止覆盖不同的既有文件与任何契约清单。 */
internal fun runSdk(start: Path, command: SdkCommand): Int {
    val document = loadContractDocument(start, command.contract)
    val files = when (command.language) {
        "typescript" -> listOf(PlannedFile("kotandem-client.ts", generateTypeScript(document.manifest)))
        "swift" -> listOf(PlannedFile("KotandemClient.swift", generateSwift(document.manifest)))
        else -> throw CliUsageException("Invalid SDK language: use typescript or swift")
    }
    val outDir = resolveSdkOutputDirectory(start, command.out)
    if (Files.isSymbolicLink(outDir)) {
        throw CliRuntimeException("Refusing to write the SDK into a symbolic link: ${command.out}")
    }
    if (Files.exists(outDir, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(outDir, LinkOption.NOFOLLOW_LINKS)) {
        throw CliRuntimeException("SDK output is not a directory: ${command.out}")
    }
    if (command.check) {
        if (!Files.isDirectory(outDir)) throw sdkOutOfDate(command.out)
        for (file in files) {
            val existing = try {
                readExisting(outDir, file.relativePath)
            } catch (_: CliRuntimeException) {
                throw sdkOutOfDate(command.out)
            }
            if (existing != file.content) throw sdkOutOfDate(command.out)
        }
        println("SDK output is up to date: ${command.out}")
        return 0
    }
    val conflicts = mutableListOf<String>()
    if (Files.exists(outDir, LinkOption.NOFOLLOW_LINKS)) {
        for (file in files) {
            val target = resolveSafe(outDir, file.relativePath)
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) continue
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                throw CliRuntimeException("SDK output target is not a regular file: ${file.relativePath}")
            }
            val existing = try {
                Files.readString(target)
            } catch (_: IOException) {
                throw CliRuntimeException("Cannot read existing SDK file: ${file.relativePath}")
            }
            if (existing != file.content) conflicts.add(file.relativePath)
        }
    }
    if (conflicts.isNotEmpty() && !command.force) {
        throw CliRuntimeException(
            "SDK output already exists with different content: ${conflicts.joinToString()}. " +
                "Re-run with --force to overwrite the generated files."
        )
    }
    try {
        Files.createDirectories(outDir)
    } catch (_: IOException) {
        throw CliRuntimeException("Cannot create SDK output directory: ${command.out}")
    }
    val planFiles = files.map { file ->
        val target = resolveSafe(outDir, file.relativePath)
        if (sameFile(target, document.path)) {
            throw CliRuntimeException("Refusing to overwrite the contract manifest with SDK output: ${file.relativePath}")
        }
        val existing = if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.readString(target)
            } catch (_: IOException) {
                throw CliRuntimeException("Cannot read existing SDK file: ${file.relativePath}")
            }
        } else null
        val original = if (command.force && existing != null && existing != file.content) existing else null
        file.copy(original = original)
    }
    val applied = applyPlan(outDir, GenerationPlan(planFiles, emptyList()))
    println("Generated ${command.language} SDK in ${command.out}")
    if (applied.created.isNotEmpty()) {
        println("Created:")
        applied.created.forEach { println("  $it") }
    }
    if (applied.updated.isNotEmpty()) {
        println("Updated:")
        applied.updated.forEach { println("  $it") }
    }
    if (applied.unchanged.isNotEmpty()) {
        println("Unchanged:")
        applied.unchanged.forEach { println("  $it") }
    }
    if (command.language == "typescript") {
        println("TypeScript SDK includes createKoTandemFetchTransport for unary RPC/HTTP, SSE and optional WebSocket subscriptions.")
    } else {
        println("Swift SDK includes KotandemURLSessionTransport and generated API adapters.")
    }
    return 0
}

private fun sdkOutOfDate(display: String): CliRuntimeException = CliRuntimeException(
    "SDK output is missing or out of date: $display. Re-run the sdk command without --check to regenerate it."
)

private fun resolveSdkOutputDirectory(start: Path, raw: String): Path {
    val path = try {
        Path.of(raw)
    } catch (_: InvalidPathException) {
        throw CliUsageException("Invalid SDK output directory")
    }
    return (if (path.isAbsolute) path else start.resolve(path)).normalize()
}

private fun sameFile(first: Path, second: Path): Boolean {
    val left = first.toAbsolutePath().normalize()
    val right = second.toAbsolutePath().normalize()
    if (left == right) return true
    if (!Files.exists(left) || !Files.exists(right)) return false
    return try {
        Files.isSameFile(left, right)
    } catch (_: IOException) {
        false
    }
}

private fun allocateSdkNames(manifest: ContractManifest): SdkNames {
    val allocator = SdkNameAllocator()
    val types = linkedMapOf<String, String>()
    for (type in manifest.types.sortedBy { it.name }) {
        val simple = type.name.substringAfterLast('.')
        types[type.name] = allocator.allocate(simple, qualifiedTypeName(type.name))
    }
    val clients = linkedMapOf<String, String>()
    val factories = linkedMapOf<String, String>()
    val requests = linkedMapOf<String, String>()
    for (api in manifest.apis.sortedBy { it.name }) {
        val simple = api.name.substringAfterLast('.')
        val client = allocator.allocate("${simple}Client", "${qualifiedTypeName(api.name)}Client")
        clients[api.name] = client
        for (method in api.methods.sortedBy { it.route }) {
            val methodPart = pascalName(method.method)
            requests[method.route] = allocator.allocate(
                "$simple$methodPart" + "Request",
                "${qualifiedTypeName(api.name)}$methodPart" + "Request",
            )
        }
        factories[api.name] = allocator.allocate("create$client", "create${qualifiedTypeName(api.name)}Client")
    }
    return SdkNames(types = types, clients = clients, factories = factories, requests = requests)
}

private fun qualifiedTypeName(value: String): String =
    value.split('.').joinToString("") { pascalName(it) }

private fun pascalName(value: String): String =
    if (value.isEmpty()) value else value.replaceFirstChar { it.uppercaseChar() }

internal fun tsStringLiteral(value: String): String = JsonPrimitive(value).toString()

private fun commentSafe(value: String): String = buildString {
    for (char in value) {
        when {
            char.isISOControl() || char == '\u2028' || char == '\u2029' -> append(' ')
            else -> append(char)
        }
    }
}.replace("*/", "* /")

private fun policyFlags(method: ContractMethod): String = listOf(
    if (method.anonymous) "anonymous" else "authenticated",
    if (method.readOnly) "read-only" else "read-write",
    if (method.idempotent) "idempotent" else "non-idempotent",
    if (method.streaming) "streaming" else "unary",
).joinToString(", ")

private fun endpointDescription(method: ContractMethod): String =
    "${(method.httpMethod ?: "POST").uppercase()} ${method.httpPath ?: "/rpc/${method.route}"}"

private fun accessDescription(method: ContractMethod): String {
    val roles = method.roles.sorted().joinToString(", ").ifEmpty { "none" }
    val permissions = method.permissions.sorted().joinToString(", ").ifEmpty { "none" }
    return "Roles: ${commentSafe(roles)}; permissions: ${commentSafe(permissions)}."
}

private fun tsType(reference: ContractTypeRef, names: SdkNames): String {
    val base = if (reference.raw) {
        "unknown"
    } else {
        when (reference.name) {
            "kotlin.String", "kotlin.Char" -> "string"
            "kotlin.Boolean" -> "boolean"
            "kotlin.Byte", "kotlin.Short", "kotlin.Int", "kotlin.Long", "kotlin.Float", "kotlin.Double" -> "number"
            "kotlin.Unit" -> "void"
            "kotlin.ByteArray" -> "Array<number>"
            "kotlin.collections.List", "kotlin.collections.Set" -> {
                val item = reference.arguments.getOrNull(0)?.let { tsType(it, names) } ?: "unknown"
                "Array<$item>"
            }
            "kotlin.collections.Map" -> {
                val value = reference.arguments.getOrNull(1)?.let { tsType(it, names) } ?: "unknown"
                "Record<string, $value>"
            }
            else -> names.types[reference.name] ?: "unknown"
        }
    }
    return if (reference.nullable) "$base | null" else base
}

private fun tsMethodName(name: String): String =
    if (asciiIdentifierPattern.matches(name) && name !in tsReservedWords) name else tsStringLiteral(name)

private fun generateTypeScript(manifest: ContractManifest): String {
    val names = allocateSdkNames(manifest)
    val text = StringBuilder()
    fun line(value: String = "") {
        text.append(value).append('\n')
    }
    line("// Generated by the KoTandem CLI from a kotandem-contract-manifest v1 document.")
    line("// Do not edit this file by hand; regenerate it with the sdk command.")
    line("//")
    line("// The bundled transport uses fetch and SSE, or a caller-supplied WebSocket factory.")
    line("// A \"?\" property has a default value in the contract and")
    line("// \"| null\" marks a nullable type.")
    line()
    val routes = manifest.apis.flatMap { it.methods }.map { it.route }.sorted()
    line("/** Stable route identifiers from the contract manifest. */")
    if (routes.isEmpty()) {
        line("export type RpcRoute = never;")
    } else {
        line("export type RpcRoute =")
        routes.forEachIndexed { index, route ->
            val ending = if (index == routes.lastIndex) ";" else ""
            line("    | ${tsStringLiteral(route)}$ending")
        }
    }
    line()
    line("/** Options accepted by the generated call wrapper. */")
    line("export interface KotandemCallOptions {")
    line("    /** Caller-owned cancellation signal passed to the host transport. */")
    line("    readonly signal?: AbortSignal;")
    line("}")
    line()
    line("/** Adapter contract implemented over the host's existing KoTandem transport. */")
    line("export interface KotandemTransport {")
    line("    /** Send one unary request for a stable route. */")
    line("    call<Response>(route: RpcRoute, request: unknown, options?: KotandemCallOptions): Promise<Response>;")
    line("    /** Open one streaming request; yields decoded response values. */")
    line("    stream<Element>(route: RpcRoute, request: unknown, options?: KotandemCallOptions): AsyncIterable<Element>;")
    line("}")
    line()
    for (type in manifest.types.sortedBy { it.name }) {
        val generatedName = names.types.getValue(type.name)
        when (type.kind) {
            "class" -> {
                line("/** KoTandem DTO `${type.name}`. */")
                line("export interface $generatedName {")
                for (field in type.fields.sortedBy { it.name }) {
                    val optional = if (field.defaultValue) "?" else ""
                    line("    ${tsStringLiteral(field.name)}$optional: ${tsType(field.type, names)};")
                }
                line("}")
            }
            "enum" -> {
                line("/** KoTandem enum `${type.name}`; values are the wire strings. */")
                val values = type.enumValues.sorted().joinToString(" | ") { tsStringLiteral(it) }
                line("export type $generatedName = ${values.ifEmpty { "never" }};")
            }
            else -> {
                line("/** Opaque KoTandem type `${type.name}`; the manifest records a signature instead of fields. */")
                line("export type $generatedName = { [key: string]: unknown };")
            }
        }
        line()
    }
    for (api in manifest.apis.sortedBy { it.name }) {
        for (method in api.methods.sortedBy { it.route }) {
            val request = names.requests.getValue(method.route)
            line("/** Request payload for route `${method.route}` (${endpointDescription(method)}). */")
            line("export interface $request {")
            for (parameter in method.parameters.sortedBy { it.name }) {
                line("    ${tsStringLiteral(parameter.name)}: ${tsType(parameter.type, names)};")
            }
            line("}")
            line()
        }
    }
    for (api in manifest.apis.sortedBy { it.name }) {
        line("/** Client methods for KoTandem API `${api.name}`. */")
        line("export interface ${names.clients.getValue(api.name)} {")
        for (method in api.methods.sortedBy { it.route }) {
            line("    /**")
                line("     * Route `${method.route}`; ${endpointDescription(method)}.")
                line("     * Policy: ${policyFlags(method)}.")
                line("     * ${accessDescription(method)}")
                method.deprecatedSince?.let { since ->
                    val replacement = method.deprecatedReplacement?.let { "; use $it" }.orEmpty()
                    line("     * @deprecated Deprecated since $since$replacement.")
                }
            line("     */")
            val request = names.requests.getValue(method.route)
            val result = tsType(method.returns, names)
            val resultType = if (method.streaming) "AsyncIterable<$result>" else "Promise<$result>"
            line("    ${tsMethodName(method.method)}(request: $request, options?: KotandemCallOptions): $resultType;")
        }
        line("}")
        line()
    }
    for (api in manifest.apis.sortedBy { it.name }) {
        line("/** Create a client for KoTandem API `${api.name}` over a host-provided transport. */")
        line("export function ${names.factories.getValue(api.name)}(transport: KotandemTransport): ${names.clients.getValue(api.name)} {")
        if (api.methods.isEmpty()) {
            line("    return {};")
        } else {
            line("    return {")
            for (method in api.methods.sortedBy { it.route }) {
                val request = names.requests.getValue(method.route)
                val result = tsType(method.returns, names)
                val resultType = if (method.streaming) "AsyncIterable<$result>" else "Promise<$result>"
                line("        ${tsMethodName(method.method)}(request: $request, options?: KotandemCallOptions): $resultType {")
                val call = if (method.streaming) {
                    "transport.stream<$result>(${tsStringLiteral(method.route)}, request, options)"
                } else {
                    "transport.call<$result>(${tsStringLiteral(method.route)}, request, options)"
                }
                line("            return $call;")
                line("        },")
            }
            line("    };")
        }
        line("}")
        line()
    }
    appendTypeScriptFetchTransport(text, manifest)
    return text.toString().trimEnd() + "\n"
}

internal fun swiftType(reference: ContractTypeRef, names: SdkNames): String {
    val base = if (reference.raw) {
        "KotandemUnknownValue"
    } else {
        when (reference.name) {
            "kotlin.String", "kotlin.Char" -> "String"
            "kotlin.Boolean" -> "Bool"
            "kotlin.Byte" -> "Int8"
            "kotlin.Short" -> "Int16"
            "kotlin.Int" -> "Int"
            "kotlin.Long" -> "Int64"
            "kotlin.Float" -> "Float"
            "kotlin.Double" -> "Double"
            "kotlin.Unit" -> "Void"
            "kotlin.ByteArray" -> "[UInt8]"
            "kotlin.collections.List" -> "[${reference.arguments.getOrNull(0)?.let { swiftType(it, names) } ?: "KotandemUnknownValue"}]"
            "kotlin.collections.Set" -> "Set<${reference.arguments.getOrNull(0)?.let { swiftType(it, names) } ?: "KotandemUnknownValue"}>"
            "kotlin.collections.Map" -> {
                val key = reference.arguments.getOrNull(0)?.let { swiftType(it, names) } ?: "String"
                val value = reference.arguments.getOrNull(1)?.let { swiftType(it, names) } ?: "KotandemUnknownValue"
                "[$key: $value]"
            }
            else -> names.types[reference.name] ?: "KotandemUnknownValue"
        }
    }
    return if (reference.nullable) "$base?" else base
}

internal fun swiftStringLiteral(value: String): String = buildString {
    append('"')
    for (char in value) {
        when (char) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '\u0000' -> append("\\0")
            else -> if (char.isISOControl()) append("\\u{${char.code.toString(16)}}") else append(char)
        }
    }
    append('"')
}

internal fun swiftPropertyNames(rawNames: List<String>, enclosingType: String): List<String> {
    val used = mutableSetOf(enclosingType, "CodingKeys")
    return rawNames.map { raw ->
        var candidate = raw
        if (!asciiIdentifierPattern.matches(candidate) || candidate in swiftReservedWords) {
            candidate += "Field"
        }
        if (candidate in used) {
            val base = candidate
            var index = 2
            while ("${base}_$index" in used) index++
            candidate = "${base}_$index"
        }
        used.add(candidate)
        candidate
    }
}

private fun swiftEnumCaseNames(values: List<String>, enumName: String): List<String> {
    val used = mutableSetOf(enumName, "CodingKeys", "rawValue")
    return values.map { raw ->
        var candidate = raw.map { if (it.isLetterOrDigit() || it == '_') it else '_' }.joinToString("")
        if (candidate.isEmpty() || candidate == "_") candidate = "value"
        if (!candidate.first().isLetter() && candidate.first() != '_') {
            candidate = "value_$candidate"
        }
        if (candidate in swiftReservedWords) candidate += "Case"
        if (candidate in used) {
            val base = candidate
            var index = 2
            while ("${base}_$index" in used) index++
            candidate = "${base}_$index"
        }
        used.add(candidate)
        candidate
    }
}

internal fun swiftCamelCaseNames(values: List<String>, enumName: String): List<String> {
    val used = mutableSetOf(enumName, "CodingKeys", "rawValue")
    return values.map { raw ->
        val parts = raw.split('_').filter { it.isNotEmpty() }
        var candidate = if (parts.isEmpty()) {
            "value"
        } else {
            parts.mapIndexed { index, part ->
                val cleaned = part.filter { it.isLetterOrDigit() }
                if (cleaned.isEmpty()) "" else if (index == 0) cleaned.lowercase() else cleaned.replaceFirstChar { it.uppercaseChar() }
            }.joinToString("")
        }
        if (candidate.isEmpty() || !candidate.first().isLetter()) candidate = "code_$candidate"
        if (candidate in swiftReservedWords) candidate += "Code"
        if (candidate in used) {
            val base = candidate
            var index = 2
            while ("${base}_$index" in used) index++
            candidate = "${base}_$index"
        }
        used.add(candidate)
        candidate
    }
}

internal fun swiftCallableName(name: String): String =
    if (name in swiftReservedWords) "`$name`" else name

private fun manifestUsesRawType(manifest: ContractManifest): Boolean {
    val pending = ArrayDeque<ContractTypeRef>()
    for (api in manifest.apis) {
        for (method in api.methods) {
            for (parameter in method.parameters) pending.addLast(parameter.type)
            pending.addLast(method.returns)
        }
    }
    for (type in manifest.types) {
        if (type.kind == "class") {
            for (field in type.fields) pending.addLast(field.type)
        }
    }
    while (pending.isNotEmpty()) {
        val reference = pending.removeLast()
        if (reference.raw) return true
        for (argument in reference.arguments) pending.addLast(argument)
    }
    return false
}

private fun swiftRecursiveTypes(manifest: ContractManifest): Set<String> {
    val classTypes = manifest.types.filter { it.kind == "class" }.associateBy { it.name }
    val edges = linkedMapOf<String, Set<String>>()
    for (type in classTypes.values) {
        val targets = mutableSetOf<String>()
        for (field in type.fields) {
            val target = field.type.name
            if (!field.type.raw && field.type.arguments.isEmpty() && classTypes[target] != null) targets.add(target)
        }
        edges[type.name] = targets
    }
    val recursive = mutableSetOf<String>()
    for (start in edges.keys) {
        val pending = ArrayDeque<String>()
        val seen = mutableSetOf<String>()
        edges[start]?.forEach { pending.addLast(it) }
        while (pending.isNotEmpty()) {
            val current = pending.removeLast()
            if (!seen.add(current)) continue
            if (current == start) {
                recursive.add(start)
                break
            }
            edges[current]?.forEach { pending.addLast(it) }
        }
    }
    return recursive
}

private fun swiftPoisonedTypes(manifest: ContractManifest, recursive: Set<String>): Set<String> {
    val poisoned = recursive.toMutableSet()
    val classTypes = manifest.types.filter { it.kind == "class" }
    var changed = true
    while (changed) {
        changed = false
        for (type in classTypes) {
            if (type.name in poisoned) continue
            if (type.fields.any { referencesPoisoned(it.type, poisoned) }) {
                poisoned.add(type.name)
                changed = true
            }
        }
    }
    return poisoned
}

private fun referencesPoisoned(reference: ContractTypeRef, poisoned: Set<String>): Boolean {
    val pending = ArrayDeque<ContractTypeRef>()
    pending.addLast(reference)
    while (pending.isNotEmpty()) {
        val current = pending.removeLast()
        if (!current.raw && current.name in poisoned) return true
        for (argument in current.arguments) pending.addLast(argument)
    }
    return false
}

private fun generateSwift(manifest: ContractManifest): String {
    val names = allocateSdkNames(manifest)
    val recursiveTypes = swiftRecursiveTypes(manifest)
    val poisonedTypes = swiftPoisonedTypes(manifest, recursiveTypes)
    val text = StringBuilder()
    fun line(value: String = "") {
        text.append(value).append('\n')
    }
    line("// Generated by the KoTandem CLI from a kotandem-contract-manifest v1 document.")
    line("// Do not edit this file by hand; regenerate it with the sdk command.")
    line("//")
    line("// Swift SDK with URLSession transport for unary RPC/HTTP and SSE subscriptions.")
    line("// Token is a static string and there is no automatic refresh or retry; WebSocket")
    line("// multiplex is not implemented. Default value markers are not materialized in Swift")
    line("// initializers or Decodable synthesis; compile this output in your Swift target.")
    line()
    line("import Foundation")
    line("#if canImport(FoundationNetworking)")
    line("import FoundationNetworking")
    line("#endif")
    line()
    if (manifestUsesRawType(manifest)) {
        line("/// Placeholder for a type whose signature was not expanded in the manifest.")
        line("public struct KotandemUnknownValue: Codable, Equatable, Hashable, Sendable {")
        line("    public init() {}")
        line("}")
        line()
    }
    for (type in manifest.types.sortedBy { it.name }) {
        val generatedName = names.types.getValue(type.name)
        when (type.kind) {
            "class" -> {
                line("/// KoTandem DTO `${type.name}`.")
                val conformance = when {
                    type.name in recursiveTypes -> "public final class $generatedName: Codable {"
                    type.name in poisonedTypes -> "public struct $generatedName: Codable {"
                    else -> "public struct $generatedName: Codable, Equatable, Hashable, Sendable {"
                }
                line(conformance)
                val fields = type.fields.sortedBy { it.name }
                val propertyNames = swiftPropertyNames(fields.map { it.name }, generatedName)
                for ((index, field) in fields.withIndex()) {
                    line("    public var ${propertyNames[index]}: ${swiftType(field.type, names)}")
                }
                if (fields.isEmpty()) {
                    line("    public init() {}")
                } else {
                    val arguments = fields.indices.joinToString(", ") { index ->
                        "${propertyNames[index]}: ${swiftType(fields[index].type, names)}"
                    }
                    line("    public init($arguments) {")
                    for (index in fields.indices) {
                        line("        self.${propertyNames[index]} = ${propertyNames[index]}")
                    }
                    line("    }")
                    line()
                    line("    private enum CodingKeys: String, CodingKey {")
                    for ((index, field) in fields.withIndex()) {
                        if (propertyNames[index] == field.name) {
                            line("        case ${propertyNames[index]}")
                        } else {
                            line("        case ${propertyNames[index]} = ${swiftStringLiteral(field.name)}")
                        }
                    }
                    line("    }")
                }
                line("}")
            }
            "enum" -> {
                line("/// KoTandem enum `${type.name}`; raw values are the wire strings.")
                line("public enum $generatedName: String, Codable, Equatable, Hashable, Sendable {")
                val values = type.enumValues.sorted()
                val caseNames = swiftEnumCaseNames(values, generatedName)
                for ((index, value) in values.withIndex()) {
                    line("    case ${caseNames[index]} = ${swiftStringLiteral(value)}")
                }
                line("}")
            }
            else -> {
                line("/// Opaque KoTandem type `${type.name}`; the manifest records a signature instead of fields.")
                line("public struct $generatedName: Codable, Equatable, Hashable, Sendable {")
                line("    public init() {}")
                line("}")
            }
        }
        line()
    }
    for (api in manifest.apis.sortedBy { it.name }) {
        for (method in api.methods.sortedBy { it.route }) {
            val request = names.requests.getValue(method.route)
            line("/// Request payload for route `${method.route}` (${endpointDescription(method)}).")
            val parameters = method.parameters.sortedBy { it.name }
            val poisoned = parameters.any { referencesPoisoned(it.type, poisonedTypes) }
            if (poisoned) {
                line("public struct $request: Codable {")
            } else {
                line("public struct $request: Codable, Equatable, Hashable, Sendable {")
            }
            val propertyNames = swiftPropertyNames(parameters.map { it.name }, request)
            for ((index, parameter) in parameters.withIndex()) {
                line("    public var ${propertyNames[index]}: ${swiftType(parameter.type, names)}")
            }
            if (parameters.isEmpty()) {
                line("    public init() {}")
            } else {
                val arguments = parameters.indices.joinToString(", ") { index ->
                    "${propertyNames[index]}: ${swiftType(parameters[index].type, names)}"
                }
                line("    public init($arguments) {")
                for (index in parameters.indices) {
                    line("        self.${propertyNames[index]} = ${propertyNames[index]}")
                }
                line("    }")
                line()
                line("    private enum CodingKeys: String, CodingKey {")
                for ((index, parameter) in parameters.withIndex()) {
                    if (propertyNames[index] == parameter.name) {
                        line("        case ${propertyNames[index]}")
                    } else {
                        line("        case ${propertyNames[index]} = ${swiftStringLiteral(parameter.name)}")
                    }
                }
                line("    }")
            }
            line("}")
            line()
        }
    }
    for (api in manifest.apis.sortedBy { it.name }) {
        line("/// Protocol for KoTandem API `${api.name}`; implement it over the existing transport.")
        line("public protocol ${names.clients.getValue(api.name)} {")
        for (method in api.methods.sortedBy { it.route }) {
            line("    /// Route `${method.route}`; ${endpointDescription(method)}.")
            line("    /// Policy: ${policyFlags(method)}.")
            line("    /// ${accessDescription(method)}")
            method.deprecatedSince?.let { since ->
                val replacement = method.deprecatedReplacement?.let { "; use $it" }.orEmpty()
                line("    @available(*, deprecated, message: ${swiftStringLiteral("Deprecated since $since$replacement")})")
            }
            val request = names.requests.getValue(method.route)
            val result = swiftType(method.returns, names)
            val resultType = if (method.streaming) "AsyncThrowingStream<$result, Error>" else result
            line("    func ${swiftCallableName(method.method)}(request: $request) async throws -> $resultType")
        }
        line("}")
        line()
    }
    line("/// Adapter contract implemented over the host's existing KoTandem transport.")
    line("public protocol KotandemTransport {")
    line("    func call<Request: Encodable, Response: Decodable>(route: String, request: Request) async throws -> Response")
    line("    func stream<Request: Encodable, Element: Decodable>(route: String, request: Request) -> AsyncThrowingStream<Element, Error>")
    line("}")
    appendSwiftTransport(text, manifest, names)
    return text.toString().trimEnd() + "\n"
}
