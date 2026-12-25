package io.kotandem.rpc.call

import io.kotandem.contract.codec.requestJson
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonElement

/**
 * Project Name: KoTandem
 * Class Name: RpcPayload
 * Description: 在传输层与绑定间保留原始 JSON 文本或已构建的树，仅在调用方需要另一种表示时转换。
 */
class RpcPayload private constructor(private val encoded: String?, private val tree: JsonElement?) {
    constructor(text: String) : this(text, null)
    constructor(element: JsonElement) : this(null, element)

    /** 原始 JSON 文本保留空白和字段顺序，供幂等指纹和文本拦截器使用。 */
    fun text(): String = encoded ?: checkNotNull(tree).toString()

    /** HTTP 字段组装和响应包装直接使用已有的树。 */
    fun element(): JsonElement = tree ?: requestJson.parseToJsonElement(checkNotNull(encoded))

    internal fun <T> decode(input: DeserializationStrategy<T>): T =
        if (tree == null) requestJson.decodeFromString(input, checkNotNull(encoded))
        else requestJson.decodeFromJsonElement(input, tree)
}
