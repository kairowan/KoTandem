package io.kotandem.monitoring.tracing

import io.kotandem.core.context.RequestContext
import kotlin.random.Random

/**
 * Project Name: KoTandem
 * Class Name: Traceparent
 * Description: 校验、生成并序列化 W3C Trace Context 的 traceparent 头，不依赖外部追踪库。
 *
 * 只接受小写十六进制：版本 00 必须正好四段且长 55 个字符，trace-id 与 parent-id 不能全零。
 * 非 00 版本保留额外字段以便转发；版本 ff 和任何非法输入解析均返回 null。序列化只输出安全标识。
 */
data class Traceparent(
    val traceId: String,
    val parentId: String,
    val sampled: Boolean = true,
    val version: String = VERSION_00,
    val extraFields: List<String> = emptyList(),
) {
    init {
        require(isValidVersion(version)) { "Invalid traceparent version" }
        require(isValidTraceId(traceId)) { "Invalid traceparent trace ID" }
        require(isValidSpanId(parentId)) { "Invalid traceparent parent ID" }
        if (version == VERSION_00) {
            require(extraFields.isEmpty()) { "Version 00 traceparent has no extra fields" }
        } else {
            require(extraFields.all(::isValidExtraField)) { "Invalid traceparent extra fields" }
        }
    }

    /** 格式化为 traceparent 头字段；采样标志写成 01 或 00，并保留未来的额外字段。 */
    fun format(): String = buildString {
        append(version).append('-').append(traceId).append('-').append(parentId).append('-')
        append(if (sampled) "01" else "00")
        for (field in extraFields) append('-').append(field)
    }

    companion object {
        private const val VERSION_00 = "00"

        private val versionPattern = Regex("[0-9a-f]{2}")
        private val traceIdPattern = Regex("[0-9a-f]{32}")
        private val spanIdPattern = Regex("[0-9a-f]{16}")
        private val flagsPattern = Regex("[0-9a-f]{2}")
        private val extraFieldPattern = Regex("[0-9a-z_]{1,64}")

        /** 解析 traceparent；版本 00 要求严格的 55 个字符，其他合法版本允许额外字段。 */
        fun parse(value: String): Traceparent? {
            if (value.length !in 55..512) return null
            val parts = value.split('-')
            if (parts.size < 4) return null
            val version = parts[0]
            if (!isValidVersion(version)) return null
            if (version == VERSION_00 && (parts.size != 4 || value.length != 55)) return null
            val traceId = parts[1]
            val parentId = parts[2]
            val flags = parts[3]
            if (!flagsPattern.matches(flags) || !isValidTraceId(traceId) || !isValidSpanId(parentId)) return null
            val extra = parts.drop(4)
            if (extra.any { !isValidExtraField(it) }) return null
            return Traceparent(
                traceId = traceId,
                parentId = parentId,
                sampled = flags[1].digitToInt(16) and 1 == 1,
                version = version,
                extraFields = extra,
            )
        }

        /** 生成新的版本 00 traceparent，标识来自可注入的随机源且保证非全零。 */
        fun generate(random: Random = Random.Default): Traceparent = Traceparent(
            traceId = randomNonZeroHex(16, random),
            parentId = newSpanId(random),
        )

        /** 现有 traceId 恰为 32 位小写十六进制时沿用并生成新的 parent-id，否则返回 null。 */
        fun fromTraceId(traceId: String, random: Random = Random.Default): Traceparent? =
            if (isValidTraceId(traceId)) {
                Traceparent(traceId = traceId, parentId = randomNonZeroHex(8, random))
            } else {
                null
            }

        /** 沿用 RequestContext 中已有的 traceId 并生成新的 parent-id；非 W3C 标识形态时返回 null。 */
        fun fromRequestContext(context: RequestContext, random: Random = Random.Default): Traceparent? =
            fromTraceId(context.traceId, random)

        /** 判断值是否为非全零的 32 位小写十六进制 trace-id。 */
        fun isValidTraceId(value: String): Boolean = traceIdPattern.matches(value) && value.any { it != '0' }

        /** 判断值是否为非全零的 16 位小写十六进制 span-id；与 parent-id 共用同一格式。 */
        fun isValidSpanId(value: String): Boolean = spanIdPattern.matches(value) && value.any { it != '0' }

        /** 生成新的非全零 16 位小写十六进制 span-id。 */
        fun newSpanId(random: Random = Random.Default): String = randomNonZeroHex(8, random)

        private fun isValidVersion(version: String): Boolean = version != "ff" && versionPattern.matches(version)

        private fun isValidExtraField(value: String): Boolean = extraFieldPattern.matches(value)

        private fun randomNonZeroHex(bytes: Int, random: Random): String {
            while (true) {
                val data = random.nextBytes(bytes)
                if (data.any { it != 0.toByte() }) return data.toHex()
            }
        }
    }
}

private fun ByteArray.toHex(): String = buildString(size * 2) {
    for (byte in this@toHex) {
        val value = byte.toInt() and 0xff
        append(hexDigits[value ushr 4])
        append(hexDigits[value and 0x0f])
    }
}

private const val hexDigits = "0123456789abcdef"
