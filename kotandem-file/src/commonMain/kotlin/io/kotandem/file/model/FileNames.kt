package io.kotandem.file.model

/**
 * Project Name: KoTandem
 * Class Name: FileNames
 * Description: 校验文件标识和展示名，并提取小写扩展名，拒绝空值、路径分隔符和控制字符。
 *
 * 文件标识是存储键，采用比展示名更严格的 ASCII 规则，且不允许点号，因此可以直接作为本地存储的
 * 文件名。展示名允许各语言 Unicode 字符，可以含空格和内部点号，但不会用于拼接存储路径；读取、下载和
 * 展示仍应把名称视为不可信文本并按上下文转义。命名规则保持平台无关，不会因为大小写不敏感的文件系统
 * 而改变。
 */
object FileNames {
    private val ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,${FileLimits.MAX_ID_LENGTH - 1}}")

    /** 判断存储标识是否安全；合法值长度为 1 到 [FileLimits.MAX_ID_LENGTH]，首字符为 ASCII 字母或数字。 */
    fun isValidId(value: String): Boolean = ID_PATTERN.matches(value)

    /** 校验并返回存储标识；非法值抛出 [IllegalArgumentException]，错误文本不回显输入。 */
    fun requireId(value: String): String {
        require(isValidId(value)) { "Invalid file identifier" }
        return value
    }

    /**
     * 判断展示名是否合法：非空且不仅含空白字符，长度不超过 [FileLimits.MAX_FILE_NAME_LENGTH]，
     * 不含 `/`、`\`、`.`/`..`、ASCII 控制字符、Unicode 格式方向控制字符和行分隔符。
     */
    fun isValidName(value: String): Boolean {
        if (value.length > FileLimits.MAX_FILE_NAME_LENGTH || value.isBlank()) return false
        if (value == "." || value == "..") return false
        return value.none { it == '/' || it == '\\' || isDisallowedNameCharacter(it) }
    }

    /** 校验并返回展示名；非法值抛出 [IllegalArgumentException]，错误文本不回显输入。 */
    fun requireName(value: String): String {
        require(isValidName(value)) { "Invalid file name" }
        return value
    }

    /**
     * 取最后一个点号后的扩展名并转为小写，不带前导点；没有扩展名、结尾是点号或以点号开头的隐藏文件名
     * 返回空字符串。本函数不校验名称合法性，扩展名白名单匹配由
     * [io.kotandem.file.transfer.FilePolicy] 负责。
     */
    fun extensionOf(value: String): String {
        val dot = value.lastIndexOf('.')
        if (dot <= 0 || dot == value.lastIndex) return ""
        return value.substring(dot + 1).lowercase()
    }

    private fun isDisallowedNameCharacter(character: Char): Boolean {
        val code = character.code
        return code < 0x20 ||
            code in 0x7F..0x9F ||
            code == 0x200E ||
            code == 0x200F ||
            code in 0x202A..0x202E ||
            code in 0x2066..0x2069 ||
            code == 0x2028 ||
            code == 0x2029 ||
            code == 0xFEFF
    }
}
