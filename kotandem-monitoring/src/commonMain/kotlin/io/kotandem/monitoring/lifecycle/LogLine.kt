package io.kotandem.monitoring.lifecycle

import kotlinx.serialization.json.JsonPrimitive

/**
 * Project Name: KoTandem
 * Class Name: LogLine
 * Description: 在日志消费协程内写入白名单字段，含转义字符或非 ASCII 的字符串交给 JSON 库编码。
 */
internal class LogLine {
    private val buffer = StringBuilder(1280)
    private val digits = CharArray(19)

    fun encode(fields: LogLine.() -> Unit): String {
        buffer.clear()
        buffer.append('{')
        fields()
        return buffer.append('}').toString()
    }

    fun put(key: String, value: String) {
        field(key)
        if (value.all { it in ' '..'~' && it != '"' && it != '\\' }) {
            buffer.append('"').append(value).append('"')
        } else {
            buffer.append(JsonPrimitive(value).toString())
        }
    }

    fun put(key: String, value: Long) {
        field(key)
        // Native 的 append(Long) 会先构造十进制字符串。复用消费协程私有的数字缓冲区。
        if (value < 0) {
            buffer.append(value)
            return
        }
        var rest = value
        var pos = digits.size
        do {
            digits[--pos] = '0' + (rest % 10).toInt()
            rest /= 10
        } while (rest != 0L)
        buffer.appendRange(digits, pos, digits.size)
    }

    fun put(key: String, value: Int) = put(key, value.toLong())

    fun database(metrics: DatabaseMetrics) {
        field("database")
        buffer.append('{')
        metrics.writeFields(this)
        buffer.append('}')
    }

    // 键只来自本模块的白名单字面量，禁止传入请求或配置中的字段名。
    private fun field(key: String) {
        if (buffer.last() != '{') buffer.append(',')
        buffer.append('"').append(key).append("\":")
    }
}
