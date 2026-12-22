package io.kotandem.file.transfer

import io.kotandem.file.model.FileRange

/** HTTP 单区间字节 Range 的解析拒绝原因。 */
enum class HttpRangeError {
    /** 语法不符合 `bytes=start-end`、`bytes=start-` 或 `bytes=-suffix`。 */
    Malformed,

    /** 区间单位不是 bytes；RFC 允许服务端忽略此类头并返回完整内容。 */
    UnsupportedUnit,

    /** 请求了多个区间，本模块只支持单区间。 */
    MultipleRanges,
}

/**
 * 解析一个 HTTP `Range` 请求头的无依赖结果，不构造响应对象。服务端据 [HttpRangeResolution.statusCode]
 * 选择 200、206 或 416；解析拒绝默认对应 400，入口也可以按 RFC 忽略该头并发送完整 200。
 */
sealed interface HttpRangeResolution {
    /** 建议的 HTTP 状态码。 */
    val statusCode: Int

    /**
     * Project Name: KoTandem
     * Class Name: Full
     * Description: 没有 Range 头或其为空白，应返回完整表示的 200 响应。
     */
    data object Full : HttpRangeResolution {
        override val statusCode: Int = 200
    }

    /**
     * Project Name: KoTandem
     * Class Name: Partial
     * Description: 可满足的单区间请求，对应 206 和 `Content-Range` 响应头。
     */
    data class Partial(val range: FileRange, val contentRange: String) : HttpRangeResolution {
        override val statusCode: Int = 206

        /** 206 响应体的字节数。 */
        val contentLength: Long get() = range.length
    }

    /**
     * Project Name: KoTandem
     * Class Name: Unsatisfiable
     * Description: 合法的 bytes 区间无法满足，对应 416 和 Content-Range 中星号斜杠加总长的格式。
     */
    data class Unsatisfiable(val contentRange: String) : HttpRangeResolution {
        override val statusCode: Int = 416
    }

    /**
     * Project Name: KoTandem
     * Class Name: Rejected
     * Description: 语法错误、非 bytes 单位或多区间，入口应拒绝或按规范忽略该 Range 头。
     */
    data class Rejected(val reason: HttpRangeError) : HttpRangeResolution {
        override val statusCode: Int = 400
    }
}

/**
 * 单区间 HTTP Range 的解析和生成辅助，仅覆盖 `bytes` 单位。
 *
 * 解析语义：`bytes=start-end` 的结束位置超过文件末尾时按 RFC 截断到最后一字节；`start >= size`、
 * `bytes=-0` 和空文件上的任何区间返回 [HttpRangeResolution.Unsatisfiable]，入口用 [unsatisfiableContentRange]
 * 生成 416 的 `Content-Range`。多区间、未知单位和非法语法返回 [HttpRangeResolution.Rejected]。本对象不校验
 * `If-Range`、不生成完整 HTTP 响应，也不处理多区间边界合并。
 */
object HttpRanges {
    /** 生成单个闭区间请求值，例如 `bytes=10-19`。 */
    fun request(range: FileRange): String = "bytes=${range.start}-${range.endInclusive}"

    /** 生成后缀区间请求值，例如 `-5` 表示末尾 5 字节；后缀必须为正数。 */
    fun suffixRequest(suffixLength: Long): String {
        require(suffixLength > 0) { "Invalid range suffix" }
        return "bytes=-$suffixLength"
    }

    /** 生成 206 的 `Content-Range` 值；区间必须完整落在非空文件内。 */
    fun contentRange(range: FileRange, totalSize: Long): String {
        require(totalSize > 0 && range.endInclusive < totalSize) { "Range outside file" }
        return "bytes ${range.start}-${range.endInclusive}/$totalSize"
    }

    /** 生成 416 的 `Content-Range` 值：bytes 后接星号、斜杠和总长；总长可以是 0。 */
    fun unsatisfiableContentRange(totalSize: Long): String {
        require(totalSize >= 0) { "Invalid total size" }
        return "bytes */$totalSize"
    }

    /**
     * 按文件总字节数解析 Range 头。头值为 null 或空白返回 [HttpRangeResolution.Full]；其余结果携带建议状态码
     * 和可直接写入响应的 `Content-Range`。总大小必须是已知的非负值，未知大小的资源不应调用本函数。
     */
    fun parse(header: String?, totalSize: Long): HttpRangeResolution {
        require(totalSize >= 0) { "Invalid total size" }
        if (header == null) return HttpRangeResolution.Full
        if (header.any { it.code < 0x20 || it.code == 0x7F }) {
            return HttpRangeResolution.Rejected(HttpRangeError.Malformed)
        }
        if (header.isBlank()) return HttpRangeResolution.Full
        val value = header.trim()
        val separator = value.indexOf('=')
        if (separator <= 0) return HttpRangeResolution.Rejected(HttpRangeError.Malformed)
        val unit = value.substring(0, separator).trim()
        if (!unit.equals("bytes", ignoreCase = true)) {
            return HttpRangeResolution.Rejected(HttpRangeError.UnsupportedUnit)
        }
        val spec = value.substring(separator + 1).trim()
        if (spec.isEmpty()) return HttpRangeResolution.Rejected(HttpRangeError.Malformed)
        if (spec.contains(',')) return HttpRangeResolution.Rejected(HttpRangeError.MultipleRanges)
        if (spec.startsWith('-')) {
            val suffixText = spec.substring(1)
            if (!isAsciiDigits(suffixText)) return HttpRangeResolution.Rejected(HttpRangeError.Malformed)
            val suffixLength = suffixText.toLongOrNull()
                ?: return HttpRangeResolution.Rejected(HttpRangeError.Malformed)
            if (suffixLength == 0L || totalSize == 0L) {
                return HttpRangeResolution.Unsatisfiable(unsatisfiableContentRange(totalSize))
            }
            val start = if (suffixLength >= totalSize) 0L else totalSize - suffixLength
            val range = FileRange(start, totalSize - 1)
            return HttpRangeResolution.Partial(range, contentRange(range, totalSize))
        }
        val dash = spec.indexOf('-')
        if (dash <= 0) return HttpRangeResolution.Rejected(HttpRangeError.Malformed)
        val startText = spec.substring(0, dash)
        val endText = spec.substring(dash + 1)
        if (!isAsciiDigits(startText)) return HttpRangeResolution.Rejected(HttpRangeError.Malformed)
        if (endText.isNotEmpty() && !isAsciiDigits(endText)) {
            return HttpRangeResolution.Rejected(HttpRangeError.Malformed)
        }
        val start = startText.toLongOrNull() ?: return HttpRangeResolution.Rejected(HttpRangeError.Malformed)
        val requestedEnd = if (endText.isEmpty()) {
            Long.MAX_VALUE
        } else {
            endText.toLongOrNull() ?: return HttpRangeResolution.Rejected(HttpRangeError.Malformed)
        }
        if (requestedEnd < start) return HttpRangeResolution.Rejected(HttpRangeError.Malformed)
        if (start >= totalSize) {
            return HttpRangeResolution.Unsatisfiable(unsatisfiableContentRange(totalSize))
        }
        val range = FileRange(start, minOf(requestedEnd, totalSize - 1))
        return HttpRangeResolution.Partial(range, contentRange(range, totalSize))
    }

    private fun isAsciiDigits(value: String): Boolean =
        value.isNotEmpty() && value.all { character -> character in '0'..'9' }
}
