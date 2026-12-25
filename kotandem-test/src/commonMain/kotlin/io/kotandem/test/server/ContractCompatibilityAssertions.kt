package io.kotandem.test.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val manifestJson = Json { ignoreUnknownKeys = false }

/**
 * 比较基线与候选 `contract.json`（格式版本 1），返回所有破坏性变更说明列表；返回空列表表示向后兼容。
 */
fun compareContractManifestJson(baselineJson: String, candidateJson: String): List<String> {
    val baseline = parseManifest(baselineJson, "baseline")
    val candidate = parseManifest(candidateJson, "candidate")
    val errors = mutableListOf<String>()

    val candidateApis = candidate.apis.associateBy { it.name }
    for (api in baseline.apis) {
        val nextApi = candidateApis[api.name]
        if (nextApi == null) {
            errors.add("Removed API: ${api.name}")
            continue
        }
        val nextMethods = nextApi.methods.associateBy { it.route }
        for (method in api.methods) {
            val nextMethod = nextMethods[method.route]
            if (nextMethod == null) {
                errors.add("Removed route: ${method.route} (${api.name})")
                continue
            }
            if (method.streaming != nextMethod.streaming) {
                errors.add("Changed transport mode for ${method.route}: streaming ${method.streaming} -> ${nextMethod.streaming}")
            }
            if (method.anonymous != nextMethod.anonymous) {
                errors.add("Changed access mode for ${method.route}: anonymous ${method.anonymous} -> ${nextMethod.anonymous}")
            }
            if (method.readOnly && !nextMethod.readOnly) {
                errors.add("Removed @ReadOnly from ${method.route}")
            }
            if (method.idempotent && !nextMethod.idempotent) {
                errors.add("Removed @Idempotent from ${method.route}")
            }
            if (method.httpMethod != nextMethod.httpMethod || method.httpPath != nextMethod.httpPath) {
                errors.add(
                    "Changed HTTP route for ${method.route}: " +
                        "${method.httpMethod ?: "RPC"} ${method.httpPath.orEmpty()} -> " +
                        "${nextMethod.httpMethod ?: "RPC"} ${nextMethod.httpPath.orEmpty()}",
                )
            }
            if (method.response != nextMethod.response) {
                errors.add("Changed response format for ${method.route}: ${method.response} -> ${nextMethod.response}")
            }
            if (method.returns != nextMethod.returns) {
                errors.add("Changed return type for ${method.route}: ${method.returns} -> ${nextMethod.returns}")
            }
            if (method.parameters.size != nextMethod.parameters.size) {
                errors.add(
                    "Changed parameter count for ${method.route}: " +
                        "${method.parameters.size} -> ${nextMethod.parameters.size}",
                )
            } else {
                for (index in method.parameters.indices) {
                    val before = method.parameters[index]
                    val after = nextMethod.parameters[index]
                    if (before.name != after.name || before.type != after.type ||
                        before.binding != after.binding || before.externalName != after.externalName
                    ) {
                        errors.add(
                            "Changed parameter #$index for ${method.route}: " +
                                "${before.describe()} -> ${after.describe()}",
                        )
                    }
                }
            }
        }
    }

    val candidateTypes = candidate.types.associateBy { it.name }
    for (type in baseline.types) {
        val nextType = candidateTypes[type.name]
        if (nextType == null) {
            errors.add("Removed type: ${type.name}")
            continue
        }
        if (type.kind != nextType.kind) {
            errors.add("Changed type kind for ${type.name}: ${type.kind} -> ${nextType.kind}")
            continue
        }
        when (type.kind) {
            "enum" -> {
                for (value in type.enumValues) {
                    if (value !in nextType.enumValues) {
                        errors.add("Removed enum value ${type.name}.$value")
                    }
                }
            }
            "class" -> {
                val nextFields = nextType.fields.associateBy { it.name }
                for (field in type.fields) {
                    val after = nextFields[field.name]
                    if (after == null) {
                        errors.add("Removed field ${type.name}.${field.name}")
                        continue
                    }
                    if (field.type != after.type) {
                        errors.add("Changed field type ${type.name}.${field.name}: ${field.type} -> ${after.type}")
                    }
                    if (field.defaultValue && !after.defaultValue) {
                        errors.add("Removed default value from ${type.name}.${field.name}")
                    }
                }
                val baselineFieldNames = type.fields.mapTo(mutableSetOf()) { it.name }
                for (field in nextType.fields) {
                    if (field.name !in baselineFieldNames && !field.defaultValue) {
                        errors.add("Added required field ${type.name}.${field.name} without default value")
                    }
                }
            }
        }
    }
    return errors
}

/** 断言候选契约清单相对基线完全向后兼容；若存在破坏性差异则抛出带完整差异明细的 [AssertionError]。 */
fun assertContractCompatible(baselineJson: String, candidateJson: String) {
    val diffs = compareContractManifestJson(baselineJson, candidateJson)
    if (diffs.isNotEmpty()) {
        throw AssertionError(
            "Expected compatible contract manifest, found ${diffs.size} breaking change(s):\n" +
                diffs.joinToString("\n") { "  - $it" },
        )
    }
}

/** 断言候选契约清单相对基线存在破坏性变更，并可选核对每条预期差异片段。 */
fun assertContractBreaking(
    baselineJson: String,
    candidateJson: String,
    vararg expectedFragments: String,
): List<String> {
    val diffs = compareContractManifestJson(baselineJson, candidateJson)
    if (diffs.isEmpty()) {
        throw AssertionError("Expected breaking contract changes, but manifests are compatible")
    }
    val combined = diffs.joinToString("\n")
    for (fragment in expectedFragments) {
        if (fragment !in combined) {
            throw AssertionError(
                "Expected breaking diff containing '$fragment', actual diffs:\n$combined",
            )
        }
    }
    return diffs
}

/** 保存解析后的清单顶层结构，供兼容比较函数读取。 */
private data class ParsedManifest(
    val apis: List<ParsedApi>,
    val types: List<ParsedType>,
)

/** 保存单个契约接口名及其方法清单。 */
private data class ParsedApi(
    val name: String,
    val methods: List<ParsedMethod>,
)

/** 保存单条契约路由的传输、策略、参数与返回签名。 */
private data class ParsedMethod(
    val route: String,
    val streaming: Boolean,
    val anonymous: Boolean,
    val readOnly: Boolean,
    val idempotent: Boolean,
    val httpMethod: String?,
    val httpPath: String?,
    val response: String?,
    val parameters: List<ParsedParameter>,
    val returns: String,
)

/** 保存单个方法参数的名称、类型及 HTTP 位置绑定。 */
private data class ParsedParameter(
    val name: String,
    val type: String,
    val binding: String?,
    val externalName: String?,
) {
    fun describe(): String = buildString {
        append(name)
        append(':')
        append(type)
        if (binding != null) append("[$binding:${externalName ?: name}]")
    }
}

/** 保存契约 DTO 或枚举类型的结构定义。 */
private data class ParsedType(
    val name: String,
    val kind: String,
    val fields: List<ParsedField>,
    val enumValues: Set<String>,
)

/** 保存 DTO 单个字段的类型与默认值声明。 */
private data class ParsedField(
    val name: String,
    val type: String,
    val defaultValue: Boolean,
)

private fun parseManifest(raw: String, label: String): ParsedManifest {
    val root = try {
        manifestJson.parseToJsonElement(raw).jsonObject
    } catch (error: Exception) {
        throw IllegalArgumentException("Invalid $label contract manifest JSON: ${error.message}")
    }
    val format = root["format"]?.jsonPrimitive?.contentOrNull
    val version = root["version"]?.jsonPrimitive?.intOrNull
    require(format == "kotandem-contract-manifest" && version == 1) {
        "Unsupported $label contract manifest format/version: $format / $version"
    }
    val apis = root["apis"]?.jsonArray.orEmpty().map { element ->
        val obj = element.jsonObject
        val name = requireNotNull(obj["name"]?.jsonPrimitive?.contentOrNull) { "Missing API name in $label" }
        val methods = obj["methods"]?.jsonArray.orEmpty().map { methodEl ->
            val m = methodEl.jsonObject
            val route = requireNotNull(m["route"]?.jsonPrimitive?.contentOrNull) { "Missing route in $label" }
            val params = m["parameters"]?.jsonArray.orEmpty().map { paramEl ->
                val p = paramEl.jsonObject
                ParsedParameter(
                    name = requireNotNull(p["name"]?.jsonPrimitive?.contentOrNull) { "Missing parameter name" },
                    type = renderType(p["type"] ?: error("Missing parameter type")),
                    binding = p["binding"]?.jsonPrimitive?.contentOrNull,
                    externalName = p["externalName"]?.jsonPrimitive?.contentOrNull,
                )
            }
            ParsedMethod(
                route = route,
                streaming = m["streaming"]?.jsonPrimitive?.booleanOrNull == true,
                anonymous = m["anonymous"]?.jsonPrimitive?.booleanOrNull == true,
                readOnly = m["readOnly"]?.jsonPrimitive?.booleanOrNull == true,
                idempotent = m["idempotent"]?.jsonPrimitive?.booleanOrNull == true,
                httpMethod = m["httpMethod"]?.jsonPrimitive?.contentOrNull,
                httpPath = m["httpPath"]?.jsonPrimitive?.contentOrNull,
                response = m["response"]?.jsonPrimitive?.contentOrNull,
                parameters = params,
                returns = renderType(m["returns"] ?: error("Missing returns in $label")),
            )
        }
        ParsedApi(name, methods)
    }
    val types = root["types"]?.jsonArray.orEmpty().map { element ->
        val obj = element.jsonObject
        val name = requireNotNull(obj["name"]?.jsonPrimitive?.contentOrNull) { "Missing type name in $label" }
        val kind = requireNotNull(obj["kind"]?.jsonPrimitive?.contentOrNull) { "Missing type kind in $label" }
        val fields = obj["fields"]?.jsonArray.orEmpty().map { fieldEl ->
            val f = fieldEl.jsonObject
            ParsedField(
                name = requireNotNull(f["name"]?.jsonPrimitive?.contentOrNull) { "Missing field name" },
                type = renderType(f["type"] ?: error("Missing field type")),
                defaultValue = f["defaultValue"]?.jsonPrimitive?.booleanOrNull == true,
            )
        }
        val enumValues = obj["enumValues"]?.jsonArray.orEmpty()
            .mapNotNull { it.jsonPrimitive.contentOrNull }
            .toSet()
        ParsedType(name, kind, fields, enumValues)
    }
    return ParsedManifest(apis, types)
}

private fun renderType(element: JsonElement): String {
    if (element is JsonPrimitive) return element.content
    val obj = element.jsonObject
    val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return obj.toString()
    val args = (obj["arguments"] as? JsonArray).orEmpty().map(::renderType)
    val nullable = obj["nullable"]?.jsonPrimitive?.booleanOrNull == true
    return buildString {
        append(name)
        if (args.isNotEmpty()) append(args.joinToString(", ", "<", ">"))
        if (nullable) append('?')
    }
}
