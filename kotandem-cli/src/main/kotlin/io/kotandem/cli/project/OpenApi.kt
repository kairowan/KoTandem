package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 生成或检查 OpenAPI 3.1 文档；省略 --out 时只把文档写到 stdout。 */
internal fun runOpenApi(start: Path, command: OpenApiCommand): Int {
    val document = loadContractDocument(start, command.contract)
    val text = encodeCliJson(buildOpenApiDocument(document.manifest)) + "\n"
    val out = command.out
    if (command.check) {
        if (out == null) throw CliUsageException("--check requires --out FILE")
        val target = resolveOutputPath(start, out)
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw CliRuntimeException(
                "OpenAPI document is missing: $out. Run the openapi command without --check to generate it."
            )
        }
        if (Files.isSymbolicLink(target) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw CliRuntimeException("OpenAPI output is not a regular file: $out")
        }
        val existing = try {
            Files.readString(target)
        } catch (_: IOException) {
            throw CliRuntimeException("Cannot read OpenAPI document: $out")
        }
        if (existing != text) {
            throw CliRuntimeException(
                "OpenAPI document is out of date: $out. Re-run the openapi command without --check to regenerate it."
            )
        }
        println("OpenAPI document is up to date: $out")
        return 0
    }
    if (out == null) {
        print(text)
        return 0
    }
    val target = resolveOutputPath(start, out)
    ensureSafeOpenApiTarget(target, out, document.path)
    try {
        target.parent?.let { Files.createDirectories(it) }
        Files.writeString(target, text)
    } catch (_: IOException) {
        throw CliRuntimeException("Cannot write OpenAPI document: $out")
    }
    println("Wrote OpenAPI 3.1 document: $out")
    return 0
}

/** 把清单转换为稳定排序的 OpenAPI 3.1 文档对象；类型引用只生成本地 $ref。 */
internal fun buildOpenApiDocument(manifest: ContractManifest): JsonObject {
    val types = manifest.types.associateBy { it.name }
    val operations = mutableListOf<Triple<String, String, JsonObject>>()
    for (api in manifest.apis.sortedBy { it.name }) {
        for (method in api.methods.sortedBy { it.route }) {
            if (method.streaming && method.httpMethod == null) {
                operations.add(
                    Triple(
                        "/events/${method.route}", "get",
                        buildStreamingOperation(api.name, method, types, "sse"),
                    )
                )
                operations.add(
                    Triple(
                        "/sync/${method.route}", "get",
                        buildStreamingOperation(api.name, method, types, "websocket"),
                    )
                )
            } else {
                val path = method.httpPath ?: "/rpc/${method.route}"
                val verb = (method.httpMethod ?: "POST").lowercase()
                operations.add(Triple(path, verb, buildOpenApiOperation(api.name, method, types, path, verb)))
            }
        }
    }
    val paths = buildJsonObject {
        for (path in operations.map { it.first }.distinct().sorted()) {
            put(
                path,
                buildJsonObject {
                    for ((_, verb, operation) in operations.filter { it.first == path }.sortedBy { it.second }) {
                        put(verb, operation)
                    }
                },
            )
        }
    }
    return buildJsonObject {
        put("openapi", "3.1.0")
        put(
            "info",
            buildJsonObject {
                put("title", "KoTandem contract API")
                put("version", manifest.version.toString())
                put(
                    "description",
                    "Generated from a KoTandem contract manifest. RPC routes use POST /rpc/<route>; " +
                        "manifest entries with HTTP metadata use their declared method and path. " +
                        "Components describe contract types without transport details.",
                )
            },
        )
        put("paths", paths)
        put(
            "components",
            buildJsonObject {
                put(
                    "schemas",
                    buildJsonObject {
                        for (type in manifest.types.sortedBy { it.name }) {
                            put(type.name, buildComponentSchema(type, types))
                        }
                    },
                )
            },
        )
        put(
            "x-kotandem-manifest",
            buildJsonObject {
                put("format", manifest.format)
                put("version", manifest.version)
            },
        )
    }
}

private fun resolveOutputPath(start: Path, raw: String): Path {
    val path = try {
        Path.of(raw)
    } catch (_: InvalidPathException) {
        throw CliUsageException("Invalid output path")
    }
    return (if (path.isAbsolute) path else start.resolve(path)).normalize()
}

private fun ensureSafeOpenApiTarget(target: Path, display: String, contract: Path) {
    if (Files.isSymbolicLink(target)) {
        throw CliRuntimeException("Refusing to write OpenAPI output through a symbolic link: $display")
    }
    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
        throw CliRuntimeException("OpenAPI output is not a regular file: $display")
    }
    val sameNormalized = target.toAbsolutePath().normalize() == contract.toAbsolutePath().normalize()
    val sameFile = if (Files.exists(target) && Files.exists(contract)) {
        try {
            Files.isSameFile(target, contract)
        } catch (_: IOException) {
            false
        }
    } else false
    if (sameNormalized || sameFile) {
        throw CliRuntimeException("Refusing to overwrite the contract manifest with OpenAPI output: $display")
    }
}

private fun buildOpenApiOperation(
    apiName: String,
    method: ContractMethod,
    types: Map<String, ContractType>,
    path: String,
    verb: String,
): JsonObject = buildJsonObject {
    put("operationId", method.route)
    put("summary", "${apiName.substringAfterLast('.')}.${method.method}")
    put("description", policyDescription(method))
    put("x-kotandem-api", apiName)
    put("x-kotandem-method", method.method)
    put("x-kotandem-route", method.route)
    method.apiVersion?.let { put("x-kotandem-api-version", it) }
    if (method.deprecatedSince != null) {
        put("deprecated", true)
        put(
            "x-kotandem-deprecated",
            buildJsonObject {
                put("since", method.deprecatedSince)
                method.deprecatedReplacement?.let { put("replacement", it) }
            },
        )
    }
    put("x-kotandem-transport", if (method.httpMethod == null) "rpc" else "http")
    put(
        "x-kotandem-policy",
        buildJsonObject {
            put("anonymous", method.anonymous)
            put("readOnly", method.readOnly)
            put("idempotent", method.idempotent)
            put("streaming", method.streaming)
            put("roles", buildJsonArray { method.roles.sorted().forEach { add(JsonPrimitive(it)) } })
            put("permissions", buildJsonArray { method.permissions.sorted().forEach { add(JsonPrimitive(it)) } })
            if (method.roleGroups.isNotEmpty()) put("roleGroups", policyGroups(method.roleGroups))
            if (method.permissionGroups.isNotEmpty()) put("permissionGroups", policyGroups(method.permissionGroups))
        },
    )
    method.response?.let { put("x-kotandem-response-codec", it) }
    if (method.httpMethod == null) {
        addRpcRequestBody(this, method, types)
    } else {
        addHttpParts(this, method, types, path, verb)
    }
    put(
        "responses",
        buildJsonObject {
            put(
                "200",
                buildJsonObject {
                    put("description", "Successful response")
                    put(
                        "content",
                        buildJsonObject {
                            put(
                                "application/json",
                                buildJsonObject { put("schema", successSchema(method, types)) },
                            )
                        },
                    )
                },
            )
            addErrorResponses(this, method)
        },
    )
}

private const val STANDARD_RESPONSE_CODEC = "io.kotandem.contract.response.StandardResponseCodec"
private val errorStatuses = listOf(
    "400" to "invalid_request",
    "401" to "unauthenticated",
    "403" to "forbidden",
    "404" to "not_found",
    "409" to "conflict",
    "413" to "payload_too_large",
    "415" to "unsupported_media_type",
    "429" to "rate_limited",
    "500" to "internal_error",
    "502" to "unknown_error",
    "503" to "service_unavailable",
    "504" to "deadline_exceeded",
)

private fun buildStreamingOperation(
    apiName: String,
    method: ContractMethod,
    types: Map<String, ContractType>,
    transport: String,
): JsonObject = buildJsonObject {
    val suffix = if (transport == "sse") "events" else "sync"
    put("operationId", "${method.route}.$suffix")
    put("summary", "${apiName.substringAfterLast('.')}.${method.method} ($transport)")
    put("description", policyDescription(method) + " Subscription transport: $transport.")
    put("x-kotandem-api", apiName)
    put("x-kotandem-method", method.method)
    put("x-kotandem-route", method.route)
    method.apiVersion?.let { put("x-kotandem-api-version", it) }
    if (method.deprecatedSince != null) {
        put("deprecated", true)
        put(
            "x-kotandem-deprecated",
            buildJsonObject {
                put("since", method.deprecatedSince)
                method.deprecatedReplacement?.let { put("replacement", it) }
            },
        )
    }
    put("x-kotandem-transport", transport)
    if (transport == "websocket") {
        put("x-kotandem-websocket-path", "/sync/${method.route}")
        put("x-kotandem-multiplex-path", "/sync/multiplex")
    }
    put(
        "x-kotandem-policy",
        buildJsonObject {
            put("anonymous", method.anonymous)
            put("readOnly", method.readOnly)
            put("idempotent", method.idempotent)
            put("streaming", true)
            put("roles", buildJsonArray { method.roles.sorted().forEach { add(JsonPrimitive(it)) } })
            put("permissions", buildJsonArray { method.permissions.sorted().forEach { add(JsonPrimitive(it)) } })
            if (method.roleGroups.isNotEmpty()) put("roleGroups", policyGroups(method.roleGroups))
            if (method.permissionGroups.isNotEmpty()) put("permissionGroups", policyGroups(method.permissionGroups))
        },
    )
    put(
        "parameters",
        buildJsonArray {
            add(
                buildJsonObject {
                    put("name", "input")
                    put("in", "query")
                    put("required", true)
                    put(
                        "description",
                        if (transport == "sse") "JSON 编码的订阅请求" else
                            "初始 Subscribe 帧中的 JSON input 字段",
                    )
                    put("schema", buildJsonObject { put("type", "string") })
                },
            )
            add(
                buildJsonObject {
                    put("name", "after")
                    put("in", "query")
                    put("required", false)
                    put("description", "上一次交付的 revision；SSE 也可使用 Last-Event-ID")
                    put("schema", buildJsonObject { put("type", "integer"); put("format", "int64") })
                },
            )
        },
    )
    put(
        "responses",
        buildJsonObject {
            if (transport == "sse") {
                put(
                    "200",
                    buildJsonObject {
                        put("description", "Server-Sent Events；event: delivery / heartbeat，id 为 revision")
                        put(
                            "content",
                            buildJsonObject {
                                put(
                                    "text/event-stream",
                                    buildJsonObject { put("schema", buildJsonObject { put("type", "string") }) },
                                )
                            },
                        )
                    },
                )
            } else {
                put(
                    "101",
                    buildJsonObject {
                        put("description", "WebSocket 升级；首帧 Subscribe 的 procedure 与 input 对应此路由")
                    },
                )
            }
            addErrorResponses(this, method)
        },
    )
}

private fun successSchema(method: ContractMethod, types: Map<String, ContractType>): JsonObject =
    if (method.response == STANDARD_RESPONSE_CODEC) {
        buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put("code", buildJsonObject { put("type", "integer"); put("const", 0) })
                    put("message", buildJsonObject { put("type", "string") })
                    put("data", typeSchema(method.returns, types))
                    put("requestId", nullableSchema(buildJsonObject { put("type", "string") }))
                    put("timestamp", nullableSchema(buildJsonObject { put("type", "integer"); put("format", "int64") }))
                },
            )
            put(
                "required",
                buildJsonArray {
                    listOf("code", "message", "data", "requestId", "timestamp").forEach { add(JsonPrimitive(it)) }
                },
            )
        }
    } else {
        typeSchema(method.returns, types)
    }

private fun addErrorResponses(builder: JsonObjectBuilder, method: ContractMethod) {
    val schema = if (method.response == STANDARD_RESPONSE_CODEC) standardErrorSchema() else rawErrorSchema()
    val media = buildJsonObject {
        put("content", buildJsonObject { put("application/json", buildJsonObject { put("schema", schema) }) })
    }
    for ((status, code) in errorStatuses) {
        builder.put(
            status,
            buildJsonObject {
                put("description", "KoTandem error: $code")
                put("content", media["content"] as JsonObject)
            },
        )
    }
}

private fun violationSchema(): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", buildJsonObject {
        put("field", buildJsonObject { put("type", "string") })
        put("code", buildJsonObject { put("type", "string") })
    })
    put("required", buildJsonArray { add(JsonPrimitive("field")); add(JsonPrimitive("code")) })
    put("additionalProperties", JsonPrimitive(false))
}

private fun rawErrorSchema(): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", buildJsonObject {
        put("code", buildJsonObject { put("type", "string") })
        put("fields", buildJsonObject {
            put("type", "array")
            put("items", violationSchema())
        })
    })
    put("required", buildJsonArray { add(JsonPrimitive("code")) })
    put("additionalProperties", JsonPrimitive(false))
}

private fun standardErrorSchema(): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", buildJsonObject {
        put("code", buildJsonObject { put("type", "integer") })
        put("message", buildJsonObject { put("type", "string") })
        put("data", buildJsonObject { put("type", "null") })
        put("requestId", nullableSchema(buildJsonObject { put("type", "string") }))
        put("timestamp", nullableSchema(buildJsonObject { put("type", "integer"); put("format", "int64") }))
        put("fields", buildJsonObject { put("type", "array"); put("items", violationSchema()) })
    })
    put("required", buildJsonArray {
        listOf("code", "message", "data", "requestId", "timestamp").forEach { add(JsonPrimitive(it)) }
    })
    put("additionalProperties", JsonPrimitive(false))
}

private fun policyGroups(groups: List<List<String>>): kotlinx.serialization.json.JsonArray =
    buildJsonArray {
        for (group in groups) add(buildJsonArray { group.sorted().forEach { add(JsonPrimitive(it)) } })
    }

private fun policyDescription(method: ContractMethod): String {
    val access = if (method.anonymous) "anonymous" else "authenticated"
    val mode = if (method.readOnly) "read-only" else "read-write"
    val idempotency = if (method.idempotent) "idempotent" else "non-idempotent"
    val delivery = if (method.streaming) "streaming" else "unary"
    return "KoTandem $delivery method for route ${method.route}; $access, $mode, $idempotency. " +
        "Policy details are recorded in x-kotandem-policy."
}

private fun addRpcRequestBody(
    builder: JsonObjectBuilder,
    method: ContractMethod,
    types: Map<String, ContractType>,
) {
    if (method.parameters.isEmpty()) return
    builder.put(
        "requestBody",
        buildJsonObject {
            put("required", true)
            put(
                "content",
                buildJsonObject {
                    put(
                        "application/json",
                        buildJsonObject { put("schema", parameterObjectSchema(method.parameters, types)) },
                    )
                },
            )
        },
    )
}

private fun parameterObjectSchema(
    parameters: List<ContractParameter>,
    types: Map<String, ContractType>,
): JsonObject = buildJsonObject {
    put("type", "object")
    put(
        "properties",
        buildJsonObject {
            for (parameter in parameters.sortedBy { it.name }) {
                put(parameter.name, constrainedTypeSchema(parameter.type, parameter.constraints, types))
            }
        },
    )
    put("required", buildJsonArray { parameters.map { it.name }.sorted().forEach { add(JsonPrimitive(it)) } })
    put("additionalProperties", JsonPrimitive(false))
}

private fun addHttpParts(
    builder: JsonObjectBuilder,
    method: ContractMethod,
    types: Map<String, ContractType>,
    checkedPath: String,
    verb: String,
) {
    val path = method.httpPath ?: checkedPath
    val placeholders = httpPlaceholders(path)
    val kinds = method.parameters.mapIndexed { index, parameter ->
        parameter.binding?.let { raw ->
            contractBindingKind(raw)
                ?: throw CliRuntimeException(
                    "Invalid contract manifest: apis.methods.parameters[$index].binding: unsupported parameter binding"
                )
        }
    }
    val pathParameters = mutableListOf<Pair<String, ContractParameter>>()
    val queryParameters = mutableListOf<ContractParameter>()
    val bodyParameters = mutableListOf<ContractParameter>()
    var fallbackBody: List<ContractParameter> = emptyList()
    if (kinds.any { it != null }) {
        val pathBound = method.parameters.filterIndexed { index, _ -> kinds[index] == "path" }
        val namedParameters = placeholders.map { placeholder ->
            pathBound.firstOrNull { (it.externalName ?: it.name) == placeholder }
        }
        val useNamedMapping = namedParameters.none { it == null } && namedParameters.size == pathBound.size
        placeholders.forEachIndexed { index, placeholder ->
            val parameter = (if (useNamedMapping) namedParameters[index] else pathBound.getOrNull(index))
                ?: throw CliRuntimeException("Invalid contract manifest: HTTP path placeholders do not match path parameters")
            pathParameters.add(placeholder to parameter)
        }
        queryParameters.addAll(method.parameters.filterIndexed { index, _ -> kinds[index] == "query" })
        bodyParameters.addAll(method.parameters.filterIndexed { index, _ -> kinds[index] == "body" })
    } else {
        val byName = method.parameters.mapIndexed { index, parameter ->
            (parameter.externalName ?: parameter.name) to index
        }.toMap()
        val used = mutableSetOf<Int>()
        val matched = placeholders.map { byName[it] }
        if (placeholders.isNotEmpty() && matched.all { it != null }) {
            placeholders.forEachIndexed { index, placeholder ->
                val parameterIndex = matched[index] ?: return@forEachIndexed
                pathParameters.add(placeholder to method.parameters[parameterIndex])
                used.add(parameterIndex)
            }
        } else if (placeholders.isNotEmpty() && placeholders.size == method.parameters.size) {
            placeholders.forEachIndexed { index, placeholder ->
                pathParameters.add(placeholder to method.parameters[index])
                used.add(index)
            }
        } else if (placeholders.isNotEmpty()) {
            throw CliRuntimeException(
                "Invalid contract manifest: HTTP path parameters need binding metadata or matching parameter names"
            )
        }
        val remaining = method.parameters.filterIndexed { index, _ -> index !in used }
        if (remaining.isNotEmpty()) {
            if (verb == "get" || verb == "delete") queryParameters.addAll(remaining) else fallbackBody = remaining
        }
    }
    val entries = mutableListOf<Triple<String, String, JsonObject>>()
    for ((placeholder, parameter) in pathParameters) {
        entries.add(
            Triple(
                "path",
                placeholder,
                buildJsonObject {
                    put("name", placeholder)
                    put("in", "path")
                    put("required", true)
                    put("schema", constrainedTypeSchema(parameter.type, parameter.constraints, types))
                    if (placeholder != parameter.name) put("x-kotandem-parameter", parameter.name)
                },
            )
        )
    }
    for (parameter in queryParameters) {
        val queryName = parameter.externalName ?: parameter.name
        entries.add(
            Triple(
                "query",
                queryName,
                buildJsonObject {
                    put("name", queryName)
                    put("in", "query")
                    put("required", !parameter.type.nullable)
                    put("schema", constrainedTypeSchema(parameter.type, parameter.constraints, types))
                    if (isArrayReference(parameter.type)) {
                        put("style", "form")
                        put("explode", true)
                    }
                },
            )
        )
    }
    if (entries.isNotEmpty()) {
        builder.put(
            "parameters",
            buildJsonArray {
                entries.sortedWith(compareBy<Triple<String, String, JsonObject>> { it.first }.thenBy { it.second })
                    .forEach { add(it.third) }
            },
        )
    }
    if (bodyParameters.size == 1) {
        val parameter = bodyParameters.single()
        builder.put(
            "requestBody",
            buildJsonObject {
                put("required", !parameter.type.nullable)
                put(
                    "content",
                    buildJsonObject {
                        put(
                            "application/json",
                            buildJsonObject {
                                put("schema", constrainedTypeSchema(parameter.type, parameter.constraints, types))
                            },
                        )
                    },
                )
            },
        )
    } else if (fallbackBody.isNotEmpty()) {
        builder.put(
            "requestBody",
            buildJsonObject {
                put("required", true)
                put(
                    "content",
                    buildJsonObject {
                        put(
                            "application/json",
                            buildJsonObject { put("schema", parameterObjectSchema(fallbackBody, types)) },
                        )
                    },
                )
            },
        )
    }
}

private fun isArrayReference(reference: ContractTypeRef): Boolean {
    if (reference.raw) return false
    return reference.name == "kotlin.collections.List" || reference.name == "kotlin.collections.Set"
}

private fun buildComponentSchema(type: ContractType, types: Map<String, ContractType>): JsonObject =
    when (type.kind) {
        "class" -> buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    for (field in type.fields.sortedBy { it.name }) {
                        val schema = constrainedTypeSchema(field.type, field.constraints, types)
                        put(field.name, withDefaultMarker(schema, field.defaultValue))
                    }
                },
            )
            val required = type.fields.filter { !it.defaultValue }.map { it.name }.sorted()
            if (required.isNotEmpty()) {
                put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
            }
            put("additionalProperties", JsonPrimitive(false))
            put("x-kotandem-kind", "class")
        }
        "enum" -> buildJsonObject {
            put("type", "string")
            put("enum", buildJsonArray { type.enumValues.sorted().forEach { add(JsonPrimitive(it)) } })
            put("x-kotandem-kind", "enum")
        }
        "signature" -> buildJsonObject {
            put("type", "object")
            put(
                "description",
                "Opaque contract type: the manifest records a signature instead of fields, " +
                    "so this schema is an unconstrained JSON object.",
            )
            put("x-kotandem-kind", "signature")
        }
        else -> buildJsonObject {
            put("type", "object")
            put("description", "Unrecognized contract type kind; treated as an unconstrained JSON object.")
        }
    }

private fun withDefaultMarker(schema: JsonObject, hasDefault: Boolean): JsonObject {
    if (!hasDefault) return schema
    val result = schema.toMutableMap()
    result["x-kotandem-has-default"] = JsonPrimitive(true)
    return JsonObject(result)
}

private fun constrainedTypeSchema(
    reference: ContractTypeRef,
    constraints: List<ContractConstraint>,
    types: Map<String, ContractType>,
): JsonObject {
    val base = applyConstraints(baseTypeSchema(reference, types), constraints)
    return if (reference.nullable) nullableSchema(base) else base
}

private fun typeSchema(reference: ContractTypeRef, types: Map<String, ContractType>): JsonObject {
    val base = baseTypeSchema(reference, types)
    return if (reference.nullable) nullableSchema(base) else base
}

private fun nullableSchema(base: JsonObject): JsonObject = buildJsonObject {
    put(
        "anyOf",
        buildJsonArray {
            add(base)
            add(buildJsonObject { put("type", "null") })
        },
    )
}

private fun baseTypeSchema(reference: ContractTypeRef, types: Map<String, ContractType>): JsonObject {
    if (reference.raw) {
        return opaqueObjectSchema(
            "Unresolved type signature recorded in the contract manifest; treated as an unconstrained JSON object."
        )
    }
    return when (reference.name) {
        "kotlin.String" -> buildJsonObject { put("type", "string") }
        "kotlin.Boolean" -> buildJsonObject { put("type", "boolean") }
        "kotlin.Char" -> buildJsonObject {
            put("type", "string")
            put("minLength", 1)
            put("maxLength", 1)
        }
        "kotlin.Byte" -> buildJsonObject { put("type", "integer") }
        "kotlin.Short" -> buildJsonObject { put("type", "integer") }
        "kotlin.Int" -> buildJsonObject {
            put("type", "integer")
            put("format", "int32")
        }
        "kotlin.Long" -> buildJsonObject {
            put("type", "integer")
            put("format", "int64")
        }
        "kotlin.Float" -> buildJsonObject {
            put("type", "number")
            put("format", "float")
        }
        "kotlin.Double" -> buildJsonObject {
            put("type", "number")
            put("format", "double")
        }
        "kotlin.Unit" -> buildJsonObject {
            put("type", "object")
            put("description", "Kotlin Unit value; serialized as an empty JSON object.")
        }
        "kotlin.ByteArray" -> buildJsonObject {
            put("type", "array")
            put(
                "items",
                buildJsonObject {
                    put("type", "integer")
                    put("minimum", 0)
                    put("maximum", 255)
                },
            )
        }
        "kotlin.collections.List", "kotlin.collections.Set" -> {
            val item = reference.arguments.getOrNull(0)
            buildJsonObject {
                put("type", "array")
                put(
                    "items",
                    if (item == null) opaqueObjectSchema("Collection element type was not recorded.")
                    else typeSchema(item, types),
                )
                if (reference.name == "kotlin.collections.Set") put("uniqueItems", true)
            }
        }
        "kotlin.collections.Map" -> {
            val value = reference.arguments.getOrNull(1)
            buildJsonObject {
                put("type", "object")
                put(
                    "additionalProperties",
                    if (value == null) opaqueObjectSchema("Map value type was not recorded.")
                    else typeSchema(value, types),
                )
            }
        }
        else -> buildJsonObject {
            if (reference.name in types) {
                put("\$ref", "#/components/schemas/${reference.name}")
            } else {
                put("type", "object")
                put("description", "Unresolved contract type; treated as an unconstrained JSON object.")
            }
        }
    }
}

private fun opaqueObjectSchema(description: String): JsonObject = buildJsonObject {
    put("type", "object")
    put("description", description)
}

private fun applyConstraints(base: JsonObject, constraints: List<ContractConstraint>): JsonObject {
    if (constraints.isEmpty()) return base
    val result = base.toMutableMap()
    val type = (base["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    for (constraint in constraints) {
        when (constraint.kind) {
            "length" -> if (type == "string") {
                constraint.minimum?.let { result["minLength"] = JsonPrimitive(it) }
                constraint.maximum?.let { result["maxLength"] = JsonPrimitive(it) }
            }
            "size" -> when (type) {
                "array" -> {
                    constraint.minimum?.let { result["minItems"] = JsonPrimitive(it) }
                    constraint.maximum?.let { result["maxItems"] = JsonPrimitive(it) }
                }
                "object" -> {
                    constraint.minimum?.let { result["minProperties"] = JsonPrimitive(it) }
                    constraint.maximum?.let { result["maxProperties"] = JsonPrimitive(it) }
                }
                "string" -> {
                    constraint.minimum?.let { result["minLength"] = JsonPrimitive(it) }
                    constraint.maximum?.let { result["maxLength"] = JsonPrimitive(it) }
                }
            }
            "range" -> {
                constraint.minimum?.let { result["minimum"] = JsonPrimitive(it) }
                constraint.maximum?.let { result["maximum"] = JsonPrimitive(it) }
            }
            "matches" -> constraint.pattern?.let { result["pattern"] = JsonPrimitive(it) }
        }
    }
    result["x-kotandem-constraints"] = buildJsonArray { constraints.forEach { add(constraintJson(it)) } }
    return JsonObject(result)
}

private fun constraintJson(constraint: ContractConstraint): JsonObject = buildJsonObject {
    put("kind", constraint.kind)
    constraint.minimum?.let { put("minimum", it) }
    constraint.maximum?.let { put("maximum", it) }
    constraint.pattern?.let { put("pattern", it) }
}
