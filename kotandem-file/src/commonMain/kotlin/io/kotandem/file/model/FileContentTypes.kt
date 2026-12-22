package io.kotandem.file.model

/**
 * Project Name: KoTandem
 * Class Name: FileContentTypes
 * Description: 规范化并校验不带参数的媒体类型，输出小写 `type/subtype` 形式供策略和公开模型使用。
 *
 * 规范形式不接受通配符、参数和 Unicode 空白；[normalize] 可以从带参数的外部头值中取基础媒体类型。
 * contentType 始终是调用方提供的声明，不是文件内容的证明；入口仍应限制上传、设置 `Content-Disposition`
 * 和 `X-Content-Type-Options: nosniff`，不得仅凭它决定安全处理方式。
 */
object FileContentTypes {
    private const val TOKEN_CHARACTERS = "!#$%&'+-.^_`|~"

    /** 规范化基础媒体类型；空值、通配符、控制字符或非 ASCII 非法 token 返回 null。 */
    fun normalize(value: String): String? {
        if (value.length > 255) return null
        if (value.any { it.code < 0x20 || it.code == 0x7F }) return null
        val mediaType = value.substringBefore(';').trim().lowercase()
        val slash = mediaType.indexOf('/')
        if (slash <= 0 || slash != mediaType.lastIndexOf('/') || slash == mediaType.lastIndex) return null
        val type = mediaType.substring(0, slash)
        val subtype = mediaType.substring(slash + 1)
        if (!isToken(type) || !isToken(subtype)) return null
        return mediaType
    }

    /** 判断值是否已是规范的基础媒体类型，即与 [normalize] 的结果相等。 */
    fun isValid(value: String): Boolean = normalize(value) == value

    /** 校验并返回规范媒体类型；非法值抛出 [IllegalArgumentException]。 */
    fun requireValid(value: String): String {
        require(isValid(value)) { "Invalid file content type" }
        return value
    }

    private fun isToken(value: String): Boolean = value.isNotEmpty() && value.all { character ->
        character in 'a'..'z' || character in '0'..'9' || character in TOKEN_CHARACTERS
    }
}
