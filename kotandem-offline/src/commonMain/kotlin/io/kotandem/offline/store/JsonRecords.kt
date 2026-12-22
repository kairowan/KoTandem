package io.kotandem.offline.store

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 将字节编码为小写十六进制，避免依赖平台专有的 Base64 实现。 */
internal fun encodeHex(bytes: ByteArray): String {
    val digits = "0123456789abcdef"
    return buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            append(digits[value ushr 4])
            append(digits[value and 0x0f])
        }
    }
}

/** 解析由 [encodeHex] 生成的十六进制文本，拒绝奇数长度和非法字符。 */
internal fun decodeHex(value: String): ByteArray {
    require(value.length % 2 == 0) { "Invalid hex record" }
    fun digit(character: Char): Int = when (character) {
        in '0'..'9' -> character - '0'
        in 'a'..'f' -> character - 'a' + 10
        in 'A'..'F' -> character - 'A' + 10
        else -> throw IllegalArgumentException("Invalid hex record")
    }
    return ByteArray(value.length / 2) { index ->
        ((digit(value[index * 2]) shl 4) or digit(value[index * 2 + 1])).toByte()
    }
}

/** 读取必填 JSON 字符串，字段类型不符时抛出稳定的格式错误。 */
internal fun JsonObject.requireString(name: String): String {
    val value = this[name] as? JsonPrimitive ?: throw IllegalArgumentException("Invalid record")
    if (!value.isString) throw IllegalArgumentException("Invalid record")
    return value.content
}

/** 读取必填 JSON 整数，不接受字符串形式的数字。 */
internal fun JsonObject.requireLong(name: String): Long {
    val value = this[name] as? JsonPrimitive ?: throw IllegalArgumentException("Invalid record")
    if (value.isString) throw IllegalArgumentException("Invalid record")
    return value.content.toLongOrNull() ?: throw IllegalArgumentException("Invalid record")
}

/** 读取可空 JSON 整数，缺失或显式 null 都返回 null。 */
internal fun JsonObject.optionalLong(name: String): Long? {
    val value = this[name] ?: return null
    if (value == JsonNull) return null
    return requireLong(name)
}
