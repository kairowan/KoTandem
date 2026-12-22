package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val datasourceConfigLimit = 262_144L
private val datasourceLeafKeys =
    setOf("connection", "driver", "host", "port", "database", "username", "password")
private val datasourceEnvPattern = Regex(
    "^KOTANDEM_(?:(?:DEVELOPMENT|TEST|PRODUCTION)_)?" +
        "(?:POSTGRES|PG_(?:DRIVER|HOST|PORT|DATABASE|USERNAME|PASSWORD))$"
)
private val datasourceKeyPrefix = "kotandem.datasource.default."

/** 数据源是否已被声明及其来源名称；sources 只保存文件名和键名，不保存任何值。 */
internal data class DatasourcePresence(val configured: Boolean, val sources: List<String>)

/** 离线数据库状态：requested 为 false 时未检查配置，configured 为 null 表示未检查。 */
internal data class OfflineDatabaseStatus(
    val requested: Boolean,
    val configured: Boolean?,
    val sources: List<String>,
    val reason: String,
) {
    /** 输出稳定的 SKIP JSON 对象，绝不包含连接串、密码或环境变量值。 */
    fun toJson(): JsonObject = buildJsonObject {
        put("status", "SKIP")
        put("connected", false)
        put("requested", requested)
        put(
            "configured",
            when (val value = configured) {
                null -> JsonNull
                else -> JsonPrimitive(value)
            },
        )
        put("sources", buildJsonArray { sources.forEach { add(JsonPrimitive(it)) } })
        put("reason", reason)
    }
}

/** 只扫描配置文件、环境变量名和迁移源码，绝不打开数据源连接。 */
internal fun offlineDatabaseStatus(root: Path, requested: Boolean): OfflineDatabaseStatus {
    if (!requested) {
        return OfflineDatabaseStatus(
            requested = false,
            configured = null,
            sources = emptyList(),
            reason = "no database connection requested; offline checks only",
        )
    }
    val presence = datasourcePresence(root)
    val reason = if (presence.configured) {
        "datasource configuration present (${presence.sources.joinToString("; ")}; values hidden), " +
            "but live database queries are not implemented in this offline CLI; " +
            "use the backend binary --migration-status with explicit configuration"
    } else {
        "datasource is not configured (checked config/application*.yaml|yml|json and " +
            "KOTANDEM_* datasource environment names); no connection attempted"
    }
    return OfflineDatabaseStatus(
        requested = true,
        configured = presence.configured,
        sources = presence.sources,
        reason = reason,
    )
}

/** 只报告数据源声明位置名称；配置文件只取键路径，环境只取变量名。 */
internal fun datasourcePresence(root: Path): DatasourcePresence {
    val sources = linkedSetOf<String>()
    for (name in System.getenv().keys.sorted()) {
        if (!datasourceEnvPattern.matches(name)) continue
        if (System.getenv(name).isNullOrBlank()) continue
        sources.add("environment $name")
    }
    val configDirectory = root.resolve("config")
    if (Files.isDirectory(configDirectory)) {
        val files = try {
            Files.list(configDirectory).use { paths ->
                val result = mutableListOf<Path>()
                val iterator = paths.iterator()
                while (iterator.hasNext()) {
                    val path = iterator.next()
                    val name = path.fileName.toString()
                    if (Files.isRegularFile(path) && isApplicationConfigName(name)) result.add(path)
                }
                result.sortedBy { it.fileName.toString() }
            }
        } catch (_: IOException) {
            emptyList()
        }
        for (file in files) {
            val keys = datasourceKeys(file)
            if (keys.isEmpty()) continue
            sources.add("config/${file.fileName}: " + keys.joinToString(", ") { "$datasourceKeyPrefix$it" })
        }
    }
    val explicit = System.getenv("KOTANDEM_CONFIG")?.takeIf { it.isNotBlank() }
    if (explicit != null) {
        val path = try {
            Path.of(explicit)
        } catch (_: RuntimeException) {
            null
        }
        if (path != null && Files.isRegularFile(path)) {
            val keys = datasourceKeys(path)
            if (keys.isNotEmpty()) {
                sources.add("KOTANDEM_CONFIG file: " + keys.joinToString(", ") { "$datasourceKeyPrefix$it" })
            }
        }
    }
    return DatasourcePresence(sources.isNotEmpty(), sources.toList())
}

/** doctor --database 的只读预检入口；真实数据库连接永远以明确的 SKIP 结束。 */
internal fun checkDatabasePreflight(root: Path, report: DoctorReport) {
    val presence = datasourcePresence(root)
    if (presence.configured) {
        report.add(
            CheckStatus.PASS,
            "database-config",
            "datasource declaration found (names only): ${presence.sources.joinToString("; ")}",
        )
    } else {
        report.add(
            CheckStatus.SKIP,
            "database-config",
            "no datasource declaration found in config/application*.yaml|yml|json or " +
                "KOTANDEM_* environment names; live database checks are skipped",
        )
    }
    report.add(
        CheckStatus.SKIP,
        "database-connection",
        "this offline CLI never opens a database connection; use the backend binary " +
            "--migration-status or --migrate with explicit configuration; credential values are never printed",
    )
    val scan = scanProjectMigrations(root)
    when {
        scan.problems.isNotEmpty() -> report.add(CheckStatus.FAIL, "migration.sequence", joinLimited(scan.problems))
        scan.scripts.isEmpty() && scan.directories.isNotEmpty() -> report.add(
            CheckStatus.SKIP,
            "migration.sequence",
            "no migration script found in ${scan.directories.joinToString(", ")}",
        )
        scan.scripts.isEmpty() -> report.add(
            CheckStatus.SKIP,
            "migration.sequence",
            "no migration directory was found; nothing to sequence",
        )
        else -> {
            val next = (scan.scripts.maxOfOrNull { it.version } ?: 0) + 1
            report.add(
                CheckStatus.PASS,
                "migration.sequence",
                "${scan.scripts.size} script(s) across ${scan.directories.joinToString(", ")}; " +
                    "contiguous from 001, next version ${next.toString().padStart(3, '0')}",
            )
        }
    }
    val formatErrors = scan.scripts.flatMap { script ->
        script.analysis.formatErrors.map { "${script.relativePath}: $it" }
    }
    if (formatErrors.isNotEmpty()) {
        report.add(CheckStatus.FAIL, "migration.format", joinLimited(formatErrors))
    } else if (scan.scripts.isNotEmpty()) {
        report.add(
            CheckStatus.PASS,
            "migration.format",
            "BEGIN; ... COMMIT; envelope and allowed statements validated for ${scan.scripts.size} script(s)",
        )
    } else {
        report.add(CheckStatus.SKIP, "migration.format", "no migration script found")
    }
    val dangers = scan.scripts.flatMap { script ->
        script.analysis.dangers.map { "${script.relativePath}: $it" }
    }
    if (dangers.isNotEmpty()) {
        report.add(CheckStatus.WARN, "migration.dangerous", joinLimited(dangers))
    } else if (scan.scripts.isNotEmpty()) {
        report.add(
            CheckStatus.PASS,
            "migration.dangerous",
            "no DROP, TRUNCATE, or WHERE-less DELETE/UPDATE detected in ${scan.scripts.size} script(s)",
        )
    } else {
        report.add(CheckStatus.SKIP, "migration.dangerous", "no migration script found")
    }
}

private fun isApplicationConfigName(name: String): Boolean {
    if (!name.startsWith("application")) return false
    if (".example." in name) return false
    return name.endsWith(".yaml") || name.endsWith(".yml") || name.endsWith(".json")
}

private fun datasourceKeys(file: Path): List<String> {
    val text = try {
        if (Files.size(file) > datasourceConfigLimit) return emptyList()
        Files.readString(file)
    } catch (_: IOException) {
        return emptyList()
    }
    val name = file.fileName.toString()
    val keys = if (name.endsWith(".json")) jsonDatasourceKeys(text) else yamlDatasourceKeys(text)
    return keys.sorted()
}

private fun yamlDatasourceKeys(text: String): List<String> =
    declaredConfigPaths(text)
        .filter { it.startsWith(datasourceKeyPrefix) }
        .map { it.removePrefix(datasourceKeyPrefix) }
        .filter { it in datasourceLeafKeys }
        .distinct()

private fun jsonDatasourceKeys(text: String): List<String> {
    val root = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: SerializationException) {
        null
    } ?: return emptyList()
    val kotandem = root["kotandem"] as? JsonObject ?: return emptyList()
    val datasource = kotandem["datasource"] as? JsonObject ?: return emptyList()
    val default = datasource["default"] as? JsonObject ?: return emptyList()
    return default.keys.filter { it in datasourceLeafKeys }
}

private fun joinLimited(values: List<String>, limit: Int = 5): String {
    val shown = values.take(limit).joinToString("; ")
    return if (values.size > limit) "$shown; +${values.size - limit} more" else shown
}
