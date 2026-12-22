package io.kotandem.feature.user.contract.api

import io.kotandem.contract.codec.Procedure
import io.kotandem.contract.error.ErrorBody
import io.kotandem.sync.subscription.Ack
import io.kotandem.sync.subscription.Delivery
import io.kotandem.sync.subscription.Subscribe
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val format = Json { prettyPrint = true }

/** JVM 构建入口。生成候选清单和检查已发布基线分开执行，禁止自动覆盖基线。 */
fun main(args: Array<String>) {
    val file = File(args[1])
    when (args.first()) {
        "generate" -> {
            val manifest = contractManifest(args.drop(2).chunked(2))
            file.parentFile.mkdirs()
            file.writeText(format.encodeToString(JsonObject(manifest.mapValues { JsonPrimitive(it.value) })) + "\n")
        }
        "check" -> {
            fun read(source: File) = format.parseToJsonElement(source.readText()).jsonObject
                .mapValues { it.value.jsonPrimitive.content }
            val errors = incompatibilities(read(file), read(File(args[2])))
            check(errors.isEmpty()) { errors.joinToString("\n", "Incompatible RPC contract\n") }
        }
        else -> error("Expected generate or check")
    }
}

internal fun contractManifest(apis: List<List<String>>): Map<String, String> {
    val entries = sortedMapOf<String, String>()
    entries.describe("error", ErrorBody.serializer().descriptor)
    entries.describe("subscribe", Subscribe.serializer().descriptor)
    entries.describe("delivery", Delivery.serializer().descriptor)
    entries.describe("ack", Ack.serializer().descriptor)
    for ((api, _) in apis) {
        // 生成器要求一个接口内的方法具有相同传输模式，文件名固定为 <接口名>Procedures.kt。
        val stream = Class.forName(api).declaredMethods.any { it.returnType == Flow::class.java }
        val getters = Class.forName("${api}ProceduresKt").declaredMethods.filter {
            it.returnType == Procedure::class.java && it.parameterCount == 0
        }
        check(getters.isNotEmpty()) { "No procedures for $api" }
        for (getter in getters) {
            val method = getter.invoke(null) as Procedure<*, *>
            val route = method.name
            val access = if (method.policy.anonymous) "anonymous" else "authenticated"
            val mode = if (stream) "stream" else "rpc"
            check(entries.put(route, "$mode $access") == null) { "Duplicate route $route" }
            entries.describe("$route/input", method.input.descriptor)
            entries.describe("$route/output", method.output.descriptor)
        }
    }
    return entries
}

private fun MutableMap<String, String>.describe(path: String, type: SerialDescriptor, optional: Boolean = false) {
    // ponytail: 覆盖当前有界 DTO 和集合。递归模型需先引入可引用的类型表。
    require(path.count { it == '/' } <= 32) { "Recursive or deeply nested contract at $path" }
    val json = type.serialName.removeSuffix("?") == JsonElement.serializer().descriptor.serialName
    val kind = if (json) "JSON" else type.kind.toString()
    this[path] = kind + (if (type.isNullable) "?" else "") + (if (optional) " optional" else "")
    if (json) return
    for (index in 0 until type.elementsCount) {
        val field = type.getElementName(index).replace("~", "~0").replace("/", "~1")
        describe("$path/$field", type.getElementDescriptor(index),
            type.kind == StructureKind.CLASS && type.isElementOptional(index))
    }
}

/** 已发布路径必须保持不变。严格请求拒绝新增字段，响应只允许增加带默认值的子树。 */
internal fun incompatibilities(previous: Map<String, String>, current: Map<String, String>): List<String> {
    require(previous.isNotEmpty()) { "Empty contract baseline" }
    return buildList {
        for ((path, value) in previous) {
            if (current[path] != value) add("$path expected $value, got ${current[path] ?: "missing"}")
        }
        for ((path, value) in current) {
            if (path in previous || path.substringBeforeLast('/', "") !in previous) continue
            if ((path.substringAfter('/').startsWith("output/") || path.startsWith("error/")) &&
                value.endsWith(" optional")) continue
            add("$path added $value")
        }
    }
}
