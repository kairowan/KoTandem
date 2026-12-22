package io.kotandem.rpc.protocol

import kotlin.math.pow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 在 JSON 数据模型与 RFC 8949 CBOR 之间转换的纯 Kotlin 编解码器。
 * 支持整数、有限浮点数、文本、数组、对象、布尔和 null；字节串、标签、未定义值和非有限浮点会被拒绝。
 * 编码总是输出确定长度容器，解码同时接受确定与不定的数组/对象，并限制嵌套深度与元素总数。
 */
object CborJson {
    /** 默认最大容器嵌套深度。 */
    const val MAX_DEPTH: Int = 64

    /** 默认最多解码的元素数量，避免异常输入耗尽 CPU 与内存。 */
    const val MAX_ITEMS: Int = 100_000

    /** 将 JSON 元素编码为 CBOR 字节；超出数值或字符串长度限制时抛出 IllegalArgumentException。 */
    fun encode(element: JsonElement, maxDepth: Int = MAX_DEPTH): ByteArray {
        require(maxDepth >= 0) { "maxDepth must not be negative" }
        val writer = CborWriter(maxDepth)
        writer.value(element, 0)
        return writer.toByteArray()
    }

    /** 将 CBOR 字节解析为 JSON 元素；拒绝尾随字节、非法 UTF-8、重复对象键与不支持的 CBOR 类型。 */
    fun decode(bytes: ByteArray, maxDepth: Int = MAX_DEPTH, maxItems: Int = MAX_ITEMS): JsonElement {
        require(maxDepth >= 0 && maxItems > 0) { "Invalid CBOR limits" }
        val reader = CborReader(bytes, maxDepth, maxItems)
        val value = reader.value(0)
        require(reader.atEnd()) { "Trailing CBOR data" }
        return value
    }
}

/** 可增长的字节缓冲区，避免在公共代码中使用 JVM 或平台流类型。 */
private class CborBytes {
    private var buffer = ByteArray(64)
    private var size = 0

    fun byte(value: Int) {
        if (size == buffer.size) buffer = buffer.copyOf(buffer.size * 2)
        buffer[size++] = value.toByte()
    }

    fun bytes(values: ByteArray) {
        if (size + values.size > buffer.size) {
            var capacity = buffer.size
            while (capacity < size + values.size) capacity *= 2
            buffer = buffer.copyOf(capacity)
        }
        values.copyInto(buffer, size)
        size += values.size
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)
}

/** 递归编码 JSON 元素，所有长度以无符号 64 位参数写入并检查深度与单字符串长度。 */
private class CborWriter(private val maxDepth: Int) {
    private val out = CborBytes()

    fun toByteArray(): ByteArray = out.toByteArray()

    fun value(element: JsonElement, depth: Int) {
        require(depth <= maxDepth) { "CBOR nesting too deep" }
        when (element) {
            is JsonNull -> out.byte(0xf6)
            is JsonPrimitive -> primitive(element, depth)
            is JsonArray -> {
                head(4, element.size.toULong())
                for (item in element) value(item, depth + 1)
            }
            is JsonObject -> {
                head(5, element.size.toULong())
                for ((key, item) in element) {
                    text(key)
                    value(item, depth + 1)
                }
            }
        }
    }

    private fun primitive(element: JsonPrimitive, depth: Int) {
        if (element.isString) {
            text(element.content)
            return
        }
        when (element.content) {
            "true" -> out.byte(0xf5)
            "false" -> out.byte(0xf4)
            "null" -> out.byte(0xf6)
            else -> number(element.content, depth)
        }
    }

    private fun number(raw: String, depth: Int) {
        val integral = raw.toLongOrNull()
        if (integral != null) {
            when {
                integral >= 0 -> head(0, integral.toULong())
                integral != Long.MIN_VALUE -> head(1, (-1L - integral).toULong())
                else -> float(raw.toDouble(), depth)
            }
            return
        }
        val double = raw.toDoubleOrNull() ?: throw IllegalArgumentException("Unsupported JSON number")
        float(double, depth)
    }

    private fun float(value: Double, depth: Int) {
        require(value.isFinite()) { "Non-finite CBOR numbers are not supported" }
        require(depth <= maxDepth) { "CBOR nesting too deep" }
        out.byte(0xfb)
        val bits = value.toRawBits()
        for (shift in 56 downTo 0 step 8) out.byte(((bits ushr shift) and 0xff).toInt())
    }

    private fun text(value: String) {
        val encoded = value.encodeToByteArray()
        head(3, encoded.size.toULong())
        out.bytes(encoded)
    }

    private fun head(major: Int, argument: ULong) {
        val prefix = major shl 5
        when {
            argument < 24u -> out.byte(prefix or argument.toInt())
            argument <= 0xffu -> {
                out.byte(prefix or 24)
                out.byte(argument.toInt())
            }
            argument <= 0xffffu -> {
                out.byte(prefix or 25)
                out.byte(((argument shr 8) and 0xffu).toInt())
                out.byte((argument and 0xffu).toInt())
            }
            argument <= 0xffff_ffffu -> {
                out.byte(prefix or 26)
                for (shift in 24 downTo 0 step 8) out.byte(((argument shr shift) and 0xffu).toInt())
            }
            else -> {
                out.byte(prefix or 27)
                for (shift in 56 downTo 0 step 8) out.byte(((argument shr shift) and 0xffu).toInt())
            }
        }
    }
}

/** 有界递归解码器；每个元素都计入总数限制，容器长度在分配前先检查剩余字节。 */
private class CborReader(
    private val bytes: ByteArray,
    private val maxDepth: Int,
    private val maxItems: Int,
) {
    private var position = 0
    private var items = 0

    fun atEnd(): Boolean = position == bytes.size

    fun value(depth: Int): JsonElement {
        require(depth <= maxDepth) { "CBOR nesting too deep" }
        items += 1
        require(items <= maxItems) { "Too many CBOR items" }
        val initial = readByte()
        val major = initial ushr 5
        val additional = initial and 0x1f
        return when (major) {
            0 -> JsonPrimitive(argument(additional).toLong())
            1 -> {
                val raw = argument(additional)
                require(raw <= Long.MAX_VALUE.toULong()) { "CBOR integer out of range" }
                JsonPrimitive(-1L - raw.toLong())
            }
            2 -> throw IllegalArgumentException("CBOR byte strings are not supported")
            3 -> {
                val length = length(additional)
                JsonPrimitive(utf8(length))
            }
            4 -> array(additional, depth)
            5 -> objectMap(additional, depth)
            6 -> throw IllegalArgumentException("CBOR tags are not supported")
            7 -> simple(additional)
            else -> throw IllegalArgumentException("Invalid CBOR major type")
        }
    }

    private fun array(additional: Int, depth: Int): JsonArray {
        if (additional == 31) {
            val elements = ArrayList<JsonElement>()
            while (!atBreak()) elements += value(depth + 1)
            return JsonArray(elements)
        }
        val count = length(additional)
        require(count <= bytes.size - position) { "CBOR array length exceeds input" }
        val elements = ArrayList<JsonElement>(count)
        repeat(count) { elements += value(depth + 1) }
        return JsonArray(elements)
    }

    private fun objectMap(additional: Int, depth: Int): JsonObject {
        val fields = LinkedHashMap<String, JsonElement>()
        fun entry() {
            val key = value(depth + 1)
            require(key is JsonPrimitive && key.isString) { "CBOR map keys must be text" }
            require(key.content !in fields) { "Duplicate CBOR map key" }
            fields[key.content] = value(depth + 1)
        }
        if (additional == 31) {
            while (!atBreak()) entry()
        } else {
            val count = length(additional)
            require(count <= bytes.size - position) { "CBOR map length exceeds input" }
            repeat(count) { entry() }
        }
        return JsonObject(fields)
    }

    private fun simple(additional: Int): JsonElement = when (additional) {
        20 -> JsonPrimitive(false)
        21 -> JsonPrimitive(true)
        22 -> JsonNull
        25 -> finite(halfToDouble(((readByte() shl 8) or readByte())))
        26 -> finite(Float.fromBits(readUnsignedInt()).toDouble())
        27 -> finite(Double.fromBits(readUnsignedLong().toLong()))
        else -> throw IllegalArgumentException("Unsupported CBOR simple value")
    }

    private fun finite(value: Double): JsonPrimitive {
        require(value.isFinite()) { "Non-finite CBOR numbers are not supported" }
        return JsonPrimitive(value)
    }

    private fun halfToDouble(bits: Int): Double {
        val sign = if (bits and 0x8000 != 0) -1.0 else 1.0
        val exponent = (bits ushr 10) and 0x1f
        val fraction = bits and 0x3ff
        return sign * when (exponent) {
            0 -> fraction * 2.0.pow(-24)
            31 -> if (fraction == 0) Double.POSITIVE_INFINITY else Double.NaN
            else -> (1.0 + fraction / 1024.0) * 2.0.pow(exponent - 15)
        }
    }

    private fun atBreak(): Boolean {
        if (position < bytes.size && (bytes[position].toInt() and 0xff) == 0xff) {
            position += 1
            return true
        }
        return false
    }

    private fun utf8(length: Int): String {
        require(length <= bytes.size - position) { "CBOR text length exceeds input" }
        val slice = bytes.copyOfRange(position, position + length)
        position += length
        return try {
            slice.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("Invalid CBOR text")
        }
    }

    private fun argument(additional: Int): ULong {
        require(additional != 31) { "Indefinite length is not valid here" }
        return readArgument(additional)
    }

    private fun length(additional: Int): Int {
        val raw = argument(additional)
        require(raw <= Int.MAX_VALUE.toULong()) { "CBOR length out of range" }
        return raw.toInt()
    }

    private fun readArgument(additional: Int): ULong = when {
        additional < 24 -> additional.toULong()
        additional == 24 -> readByte().toULong()
        additional == 25 -> ((readByte() shl 8) or readByte()).toULong()
        additional == 26 -> readUnsignedInt().toULong()
        additional == 27 -> readUnsignedLong()
        else -> throw IllegalArgumentException("Invalid CBOR additional information")
    }

    private fun readByte(): Int {
        require(position < bytes.size) { "Truncated CBOR input" }
        return bytes[position++].toInt() and 0xff
    }

    private fun readUnsignedInt(): Int {
        var value = 0
        repeat(4) { value = (value shl 8) or readByte() }
        return value
    }

    private fun readUnsignedLong(): ULong {
        var value = 0UL
        repeat(8) { value = (value shl 8) or readByte().toULong() }
        return value
    }
}
