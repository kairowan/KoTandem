package io.kotandem.cli.project

/** 基础 YAML 扫描的结果：叶子键值、语法问题和明确跳过的 YAML 特性。 */
internal data class ConfigParse(
    val entries: Map<String, String>,
    val errors: List<String>,
    val skipped: List<String>,
)

/** 已知配置键校验的结果；警告不阻止 doctor 成功。 */
internal data class ConfigValidation(
    val errors: List<String>,
    val warnings: List<String>,
    val skipped: List<String>,
)

private val fullPlaceholder = Regex("\\$\\{([A-Z_][A-Z0-9_]*)}")
private val placeholderShape = Regex("\\$\\{[A-Z_][A-Z0-9_]*}")
private val obviousPlaceholder = Regex("@[A-Za-z0-9_]+@|<[^>\\s]+>|\\b(TODO|CHANGEME|REPLACE_ME)\\b", RegexOption.IGNORE_CASE)

private val clientKeys = setOf("client.host", "client.port", "client.scheme")
private val applicationKeys = setOf(
    "application.environment",
    "server.host", "server.port", "server.maxRequestBytes",
    "server.concurrency.maxRequests", "server.concurrency.maxPendingRequests",
    "server.concurrency.maxSubscriptions", "server.concurrency.maxSubscriptionsPerUser",
    "server.timeout.requestMillis", "server.timeout.queueMillis",
    "auth.token", "auth.mode", "logging.capacity", "runtime.gcTriggerPercent", "runtime.rustWorkers",
    "datasource.default.driver", "datasource.default.connection", "datasource.default.host",
    "datasource.default.port", "datasource.default.database", "datasource.default.username",
    "datasource.default.password", "datasource.default.monitoring.enabled",
    "datasource.default.monitoring.slowQueryMillis", "datasource.default.monitoring.logStatements",
    "datasource.default.monitoring.traceTransactions", "datasource.default.transaction.timeoutMillis",
    "datasource.default.pool.reloadIntervalMillis", "datasource.default.pool.maximumSize", "datasource.default.pool.acquireTimeoutMillis",
    "datasource.default.pool.idleTimeoutMillis", "datasource.default.pool.maxLifetimeMillis",
    "redis.enabled", "redis.profileCache", "redis.profileInvalidation", "redis.transport", "redis.socket", "redis.host",
    "redis.port", "redis.namespace", "redis.password", "redis.database",
)
private val sensitiveKeys = setOf(
    "auth.token", "datasource.default.password", "redis.password", "datasource.default.connection",
)

/** 返回配置文本中已声明的叶子路径集合，不含任何值；存在性预检只依赖这些键名。 */
internal fun declaredConfigPaths(text: String): Set<String> = parseKotandemYaml(text).entries.keys

/** 校验一个配置文本中的基础 YAML 结构、已知键类型、占位符和缺失环境变量。 */
internal fun validateConfig(text: String, kind: String): ConfigValidation {
    val parse = parseKotandemYaml(text)
    val errors = parse.errors.toMutableList()
    val warnings = mutableListOf<String>()
    val skipped = parse.skipped.toMutableList()
    val allowed = if (kind == "client") clientKeys else applicationKeys
    for ((path, value) in parse.entries) {
        if (!path.startsWith("kotandem.")) continue
        val key = path.removePrefix("kotandem.")
        val reference = fullPlaceholder.matchEntire(value)
        if (value.contains("\${")) {
            if (reference == null) {
                if (key in sensitiveKeys) {
                    errors.add("$key: expected a whole-value environment reference; value hidden")
                } else {
                    warnings.add("$key: embedded environment placeholder is not a whole-value reference")
                }
            } else {
                val envName = reference.groupValues[1]
                if (System.getenv(envName) == null) {
                    warnings.add("$key: environment variable $envName is not set (value hidden)")
                }
            }
        }
        if (key in sensitiveKeys && reference == null) {
            errors.add("$key: must use a whole-value environment reference; value hidden")
        }
        if (obviousPlaceholder.containsMatchIn(value)) warnings.add("$key: contains an obvious placeholder")
        if (key !in allowed) {
            warnings.add("$key: not in the offline known-key list; the application may declare it")
            continue
        }
        if (key in sensitiveKeys) continue
        fun integer(range: IntRange) {
            val number = value.toIntOrNull()
            if (number == null || number !in range) {
                errors.add("$key: expected an integer in ${range.first}..${range.last}")
            }
        }
        fun flag() {
            if (value != "true" && value != "false") errors.add("$key: expected true or false")
        }
        fun host() {
            if (value.isBlank() || value.any { it.isWhitespace() || it.isISOControl() }) {
                errors.add("$key: expected a host name without whitespace")
            }
        }
        when (key) {
            "application.environment" -> if (value !in setOf("development", "test", "production")) {
                errors.add("$key: expected development, test or production")
            }
            "server.host", "datasource.default.host", "redis.host" -> host()
            "client.host" -> host()
            "server.port" -> integer(0..65535)
            "server.maxRequestBytes" -> integer(1..16_777_216)
            "server.concurrency.maxRequests" -> integer(1..1_000_000)
            "server.concurrency.maxPendingRequests" -> integer(0..1_000_000)
            "server.concurrency.maxSubscriptions" -> integer(1..1_000_000)
            "server.concurrency.maxSubscriptionsPerUser" -> integer(1..1_000_000)
            "server.timeout.requestMillis" -> integer(1..2_147_483_647)
            "server.timeout.queueMillis" -> integer(0..2_147_483_647)
            "auth.mode" -> if (value !in setOf("demo", "accounts")) errors.add("$key: expected demo or accounts")
            "logging.capacity" -> integer(1..65536)
            "runtime.gcTriggerPercent" -> integer(51..100)
            "runtime.rustWorkers" -> integer(1..4)
            "datasource.default.driver" -> if (value !in setOf("postgresql", "sqlite", "mysql")) {
                errors.add("$key: expected postgresql, sqlite or mysql")
            }
            "datasource.default.port" -> integer(1..65535)
            "datasource.default.monitoring.enabled",
            "datasource.default.monitoring.logStatements",
            "datasource.default.monitoring.traceTransactions",
            "redis.enabled", "redis.profileCache", "redis.profileInvalidation" -> flag()
            "datasource.default.monitoring.slowQueryMillis" -> integer(0..2_147_483_647)
            "datasource.default.transaction.timeoutMillis" -> integer(0..2_147_483_647)
            "datasource.default.pool.reloadIntervalMillis" -> integer(0..3_600_000)
            "datasource.default.pool.maximumSize" -> integer(1..256)
            "datasource.default.pool.acquireTimeoutMillis" -> integer(1..60_000)
            "datasource.default.pool.idleTimeoutMillis" -> integer(0..2_147_483_647)
            "datasource.default.pool.maxLifetimeMillis" -> integer(0..2_147_483_647)
            "redis.transport" -> if (value !in setOf("unix", "tcp")) errors.add("$key: expected unix or tcp")
            "redis.port" -> integer(1..65535)
            "redis.namespace" -> if (!Regex("[a-z0-9_-]{1,48}").matches(value)) {
                errors.add("$key: expected 1..48 lowercase letters, digits, underscore or hyphen")
            }
            "redis.database" -> integer(0..2_147_483_647)
            "redis.socket" -> if (!value.startsWith('/')) errors.add("$key: expected an absolute socket path")
            "client.scheme" -> if (value !in setOf("http", "https")) errors.add("$key: expected http or https")
            "client.port" -> integer(1..65535)
        }
    }
    return ConfigValidation(errors, warnings, skipped)
}

private fun parseKotandemYaml(text: String): ConfigParse {
    val entries = linkedMapOf<String, String>()
    val errors = mutableListOf<String>()
    val skipped = mutableListOf<String>()
    if ('\u0000' in text) return ConfigParse(entries, listOf("config contains a NUL byte"), skipped)
    val lines = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val stack = mutableListOf<Pair<Int, String>>()
    val seen = mutableSetOf<String>()
    var rootIndent: Int? = null
    var previousIndent: Int? = null
    var previousWasMapping = false
    var rootSeen = false
    for ((index, raw) in lines.withIndex()) {
        val line = index + 1
        val indentEnd = raw.indexOfFirst { it != ' ' && it != '\t' }.let { if (it < 0) raw.length else it }
        val indentPart = raw.substring(0, indentEnd)
        if ('\t' in indentPart) {
            errors.add("line $line: tab indentation")
            continue
        }
        val content = raw.substring(indentEnd)
        if (content.isEmpty() || content.startsWith("#")) continue
        if (content == "---" || content == "..." || content.startsWith("%")) {
            skipped.add("line $line: document marker")
            continue
        }
        val cleaned = stripYamlComment(content).trimEnd()
        if (cleaned.isEmpty()) continue
        if (cleaned.startsWith("-") && (cleaned.length == 1 || cleaned[1].isWhitespace()) ||
            cleaned.startsWith("[") || cleaned.startsWith("{") || cleaned.startsWith("&") ||
            cleaned.startsWith("*") || cleaned.startsWith("|") || cleaned.startsWith(">") ||
            cleaned.startsWith("!") || cleaned.startsWith("?")) {
            skipped.add("line $line: YAML form outside the basic validator")
            continue
        }
        val colon = keyColon(cleaned)
        if (colon <= 0) {
            errors.add("line $line: expected 'key: value'")
            continue
        }
        val key = cleaned.substring(0, colon).trim()
        if (!Regex("[a-z][a-zA-Z0-9]*").matches(key)) {
            errors.add("line $line: invalid key name")
            continue
        }
        val rawValue = cleaned.substring(colon + 1).trim()
        if (rawValue.startsWith("[") || rawValue.startsWith("{") || rawValue.startsWith("&") ||
            rawValue.startsWith("*") || rawValue.startsWith("|") || rawValue.startsWith(">")) {
            skipped.add("line $line: YAML form outside the basic validator")
            continue
        }
        val indent = indentEnd
        if (rootIndent == null) rootIndent = indent
        if (previousIndent != null && indent > previousIndent && !previousWasMapping) {
            errors.add("line $line: unexpected indentation after a scalar value")
            continue
        }
        while (stack.isNotEmpty() && indent <= stack.last().first) stack.removeAt(stack.lastIndex)
        val atRoot = stack.isEmpty()
        if (atRoot && indent != rootIndent) {
            errors.add("line $line: unexpected indentation")
            continue
        }
        if (atRoot && key != "kotandem") {
            errors.add("line $line: expected the single root key 'kotandem'")
            continue
        }
        val path = if (atRoot) key else "${stack.last().second}.$key"
        if (!seen.add(path)) {
            errors.add("line $line: duplicate key")
            continue
        }
        val mapping = rawValue.isEmpty()
        if (atRoot && !mapping) {
            errors.add("line $line: root kotandem must be a mapping")
            continue
        }
        if (atRoot) rootSeen = true
        if (mapping) {
            stack.add(indent to path)
        } else {
            val value = unquoteYaml(rawValue) ?: run {
                errors.add("line $line: unterminated or malformed quoted value")
                null
            }
            if (value != null) entries[path] = value
        }
        previousIndent = indent
        previousWasMapping = mapping
    }
    if (!rootSeen) errors.add("config does not declare the kotandem root mapping")
    return ConfigParse(entries, errors, skipped)
}

private fun stripYamlComment(content: String): String {
    var quote: Char? = null
    var index = 0
    while (index < content.length) {
        val char = content[index]
        if (quote == '\'') {
            if (char == '\'') {
                if (index + 1 < content.length && content[index + 1] == '\'') {
                    index += 2
                    continue
                }
                quote = null
            }
            index++
            continue
        }
        if (quote == '"') {
            if (char == '\\') {
                index += 2
                continue
            }
            if (char == '"') quote = null
            index++
            continue
        }
        when (char) {
            '"', '\'' -> quote = char
            '#' -> if (index == 0 || content[index - 1].isWhitespace()) return content.substring(0, index)
        }
        index++
    }
    return content
}

private fun keyColon(content: String): Int {
    var quote: Char? = null
    var index = 0
    while (index < content.length) {
        val char = content[index]
        if (quote == '\'') {
            if (char == '\'') {
                if (index + 1 < content.length && content[index + 1] == '\'') {
                    index += 2
                    continue
                }
                quote = null
            }
            index++
            continue
        }
        if (quote == '"') {
            if (char == '\\') {
                index += 2
                continue
            }
            if (char == '"') quote = null
            index++
            continue
        }
        if (char == '"' || char == '\'') {
            quote = char
        } else if (char == ':' && (index + 1 == content.length || content[index + 1].isWhitespace())) {
            return index
        }
        index++
    }
    return -1
}

private fun unquoteYaml(raw: String): String? {
    if (raw.isEmpty() || (raw[0] != '"' && raw[0] != '\'')) {
        if (raw.startsWith("$") || placeholderShape.matches(raw)) return raw
        return raw
    }
    val quote = raw[0]
    val result = StringBuilder()
    var index = 1
    while (index < raw.length) {
        val char = raw[index]
        if (quote == '\'') {
            if (char == '\'') {
                if (index + 1 < raw.length && raw[index + 1] == '\'') {
                    result.append('\'')
                    index += 2
                    continue
                }
                return if (raw.substring(index + 1).isBlank()) result.toString() else null
            }
            result.append(char)
            index++
            continue
        }
        if (char == '\\') {
            if (index + 1 >= raw.length) return null
            result.append(
                when (val next = raw[index + 1]) {
                    'n' -> '\n'
                    't' -> '\t'
                    'r' -> '\r'
                    '"' -> '"'
                    '\\' -> '\\'
                    else -> next
                }
            )
            index += 2
            continue
        }
        if (char == '"') {
            return if (raw.substring(index + 1).isBlank()) result.toString() else null
        }
        result.append(char)
        index++
    }
    return null
}
