package io.kotandem.file.model

import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: FileRange
 * Description: 表示闭区间的字节范围 `[start, endInclusive]`，不携带对某个具体文件是否越界的信息。
 *
 * 构造时要求两端非负且顺序正确，并排除会让 [length] 溢出的 `Long.MAX_VALUE` 结束位置。
 * 是否落在文件大小内由存储的 `open` 或 HTTP Range 解析校验。
 */
@Serializable
data class FileRange(val start: Long, val endInclusive: Long) {
    init {
        require(start >= 0) { "Invalid file range start" }
        require(endInclusive >= start) { "Invalid file range end" }
        require(endInclusive < Long.MAX_VALUE) { "File range is too large" }
    }

    /** 闭区间包含的字节数，至少为 1。 */
    val length: Long get() = endInclusive - start + 1
}
