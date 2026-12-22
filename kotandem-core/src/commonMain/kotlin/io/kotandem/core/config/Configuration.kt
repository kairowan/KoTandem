package io.kotandem.core.config

/** 仅包含选项名称，禁止在错误中回显原始配置值。 */
class InvalidSetting(val key: String) : IllegalArgumentException("Invalid setting: $key")

/** 从注入的配置源读取当前环境的设置，优先使用环境专属值，再读取通用值。 */
class Configuration(private val read: (String) -> String?) {
    /** 环境名严格匹配，拼写错误不能退回开发环境。 */
    val environment: String = (read("KOTANDEM_ENV") ?: "development").also {
        if (it !in setOf("development", "test", "production")) throw InvalidSetting("ENV")
    }

    /** 使用不带 KOTANDEM 前缀的设置名。显式空值交由应用校验，不继承下一层。 */
    operator fun get(key: String): String? {
        require(key.matches(Regex("[A-Z][A-Z0-9_]*"))) { "Invalid configuration key" }
        return read("KOTANDEM_${environment.uppercase()}_$key") ?: read("KOTANDEM_$key")
    }

    /** 按显式参数、环境配置、通用配置、默认值的顺序读取十进制整数。 */
    fun integer(key: String, range: IntRange, default: Int, argument: String? = null): Int {
        require(default in range)
        val raw = argument ?: get(key) ?: return default
        if (raw.isEmpty() || raw.any { it !in '0'..'9' }) throw InvalidSetting(key)
        return raw.toIntOrNull()?.takeIf { it in range } ?: throw InvalidSetting(key)
    }
}
