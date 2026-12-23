package io.kotandem.config.source

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlScalar
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import kotlinx.serialization.json.Json
import okio.FileNotFoundException
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

/** 单个配置文件允许读取的最大 UTF-8 字节数，`read` 的实现也须遵守该上限。 */
internal const val MAX_CONFIGURATION_BYTES = 262144L
private val placeholder = Regex("""\$\{([A-Z_][A-Z0-9_]*)}""")
private val privateFields = setOf("TOKEN", "PG_PASSWORD", "REDIS_PASSWORD", "POSTGRES")

/** 将文件中的层级键映射到稳定的配置名。未声明的字段不能静默生效。 */
val serverFields: Map<String, String> = mapOf(
    "server.host" to "HOST",
    "server.port" to "PORT",
    "server.maxRequestBytes" to "MAX_REQUEST_BYTES",
    "server.concurrency.maxRequests" to "MAX_REQUESTS",
    "server.concurrency.maxPendingRequests" to "MAX_PENDING_REQUESTS",
    "server.concurrency.maxSubscriptions" to "MAX_SUBSCRIPTIONS",
    "server.concurrency.maxSubscriptionsPerUser" to "MAX_SUBSCRIPTIONS_PER_USER",
    "server.timeout.requestMillis" to "REQUEST_TIMEOUT_MS",
    "server.timeout.queueMillis" to "QUEUE_TIMEOUT_MS",
    "auth.token" to "TOKEN",
)

/** 客户端只读取自己的文件和地址，禁止将服务端配置混入应用。 */
val clientFields: Map<String, String> = mapOf(
    "client.host" to "CLIENT_HOST",
    "client.port" to "CLIENT_PORT",
    "client.scheme" to "CLIENT_SCHEME",
)

internal expect fun localFileSystem(): FileSystem

/** 读取受大小限制的 UTF-8 配置文件；缺失返回 null，其余失败只报告字段编码。 */
internal fun readConfigurationFile(path: String): String? = try {
    localFileSystem().source(path.toPath()).buffer().use {
        if (it.request(MAX_CONFIGURATION_BYTES + 1)) throw InvalidSetting("CONFIG_SIZE")
        it.readByteArray().decodeToString(throwOnInvalidSequence = true)
    }
} catch (_: FileNotFoundException) {
    null
} catch (error: InvalidSetting) {
    throw error
} catch (_: Exception) {
    throw InvalidSetting("CONFIG_FILE")
}

private fun parse(text: String, fields: Map<String, String>, json: Boolean): Map<String, String> {
    try {
        if (json) Json.parseToJsonElement(text)
        val root = Yaml.default.parseToYamlNode(text) as? YamlMap ?: throw InvalidSetting("CONFIG_FORMAT")
        val (key, content) = root.entries.entries.singleOrNull() ?: throw InvalidSetting("CONFIG_ROOT")
        if (key.content != "kotandem" || content !is YamlMap) throw InvalidSetting("CONFIG_ROOT")
        val result = mutableMapOf<String, String>()
        fun visit(map: YamlMap, prefix: String) {
            for ((name, value) in map.entries) {
                if (!name.content.matches(Regex("[a-z][a-zA-Z0-9]*"))) throw InvalidSetting("CONFIG_KEY")
                val path = prefix + name.content
                if (value is YamlMap && fields.keys.any { it.startsWith("$path.") }) {
                    visit(value, "$path.")
                } else {
                    val field = fields[path] ?: throw InvalidSetting("CONFIG_KEY")
                    if (value !is YamlScalar || field in result) throw InvalidSetting(field)
                    val raw = value.content
                    if (field in privateFields && !placeholder.matches(raw)) throw InvalidSetting(field)
                    result[field] = raw
                }
            }
        }
        visit(content, "")
        return result
    } catch (error: InvalidSetting) {
        throw error
    } catch (_: Exception) {
        // 解析器的异常可能包含配置行、凭证及本机路径。
        throw InvalidSetting("CONFIG_FORMAT")
    }
}

/**
 * 按基础文件、环境文件、开发机覆盖文件、通用环境变量、环境专属变量的顺序合并。
 * 显式指定的文件必须存在。占位符在选择最终值后解析，不执行表达式或递归替换。
 */
fun loadConfiguration(
    fields: Map<String, String>,
    environment: (String) -> String?,
    path: String? = null,
    defaultPath: String = "config/application.yaml",
    read: (String) -> String? = ::readConfigurationFile,
): Configuration {
    val base = path ?: defaultPath
    val extension = base.substringAfterLast('.')
    if (extension !in setOf("yaml", "yml", "json") || '\u0000' in base) throw InvalidSetting("CONFIG_FILE")
    val allowed = fields + ("application.environment" to "ENV")
    fun layer(name: String): Map<String, String>? = read(name)?.let { parse(it, allowed, extension == "json") }
    val primary = layer(base)
    if (primary == null && path != null) throw InvalidSetting("CONFIG_FILE")
    val profile = environment("KOTANDEM_ENV") ?: primary?.get("ENV") ?: "development"
    if (profile !in setOf("development", "test", "production")) throw InvalidSetting("ENV")
    val values = primary.orEmpty().toMutableMap()
    if (primary != null) {
        val overlays = if (profile == "development") listOf(profile, "local") else listOf(profile)
        for (name in overlays) {
            val overlay = layer("${base.substringBeforeLast('.')}-$name.$extension") ?: continue
            if ("ENV" in overlay) throw InvalidSetting("ENV")
            values.putAll(overlay)
        }
    }
    return Configuration { key ->
        if (key == "KOTANDEM_ENV") return@Configuration profile
        environment(key)?.let { return@Configuration it }
        val field = key.removePrefix("KOTANDEM_")
        val raw = values[field] ?: return@Configuration null
        val reference = placeholder.matchEntire(raw)
        if (reference != null) environment(reference.groupValues[1]) ?: throw InvalidSetting(field)
        else if ("\${" in raw) throw InvalidSetting(field)
        else raw
    }
}
