package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val migrationFilePattern = Regex("([0-9]{3})_([a-z][a-z0-9_]*)\\.sql")
private val dollarQuoteTag = Regex("\\$([a-zA-Z_][a-zA-Z0-9_]*)?\\$")
private val allowedMigrationStatement =
    Regex("^(CREATE|ALTER|INSERT|UPDATE|DELETE|DROP|COMMENT|GRANT|REVOKE)\\s", RegexOption.IGNORE_CASE)

/** 一个迁移脚本的 SQL 级静态检查结果，不执行也不连接数据库。 */
internal data class MigrationAnalysis(
    val statements: Int,
    val envelope: Boolean,
    val formatErrors: List<String>,
    val dangers: List<String>,
)

/** 一个迁移脚本的元数据、摘要与离线预检结果。 */
internal data class MigrationScript(
    val module: String,
    val relativePath: String,
    val version: Int,
    val name: String,
    val bytes: Long,
    val sha256: String,
    val analysis: MigrationAnalysis,
    val sql: String,
)

/** 工程迁移目录的扫描结果；problems 汇集文件名、可读性与连续性错误。 */
internal data class MigrationScan(
    val directories: List<String>,
    val scripts: List<MigrationScript>,
    val problems: List<String>,
)

/** 只读列出本地迁移脚本，并明确数据库连接被跳过而不是通过。 */
internal fun runMigrationStatus(start: Path, command: MigrationStatusCommand): Int {
    val root = findProjectRoot(start)
    val scan = scanProjectMigrations(root)
    val database = offlineDatabaseStatus(root, command.connect)
    if (command.json) {
        val payload = buildJsonObject {
            put("format", "kotandem-migration-status")
            put("version", 1)
            put("directories", stringArray(scan.directories))
            put("migrations", buildJsonArray { scan.scripts.forEach { add(it.statusJson()) } })
            put("contiguous", scan.problems.isEmpty())
            if (scan.problems.isEmpty()) {
                put("next_version", (scan.scripts.maxOfOrNull { it.version } ?: 0) + 1)
            } else {
                put("next_version", JsonNull)
            }
            put("problems", stringArray(scan.problems))
            put("database", database.toJson())
        }
        println(encodeCliJson(payload))
    } else {
        if (scan.directories.isEmpty()) {
            println("Migrations: no module sql directory was found")
        } else {
            println("Migrations: ${scan.scripts.size} file(s) in ${scan.directories.joinToString(", ")}")
            for (script in scan.scripts) {
                println(
                    "  ${script.relativePath}  version=${script.version.toString().padStart(3, '0')}  " +
                        "bytes=${script.bytes}  statements=${script.analysis.statements}  sha256=${script.sha256}"
                )
            }
            if (scan.problems.isEmpty()) {
                val next = (scan.scripts.maxOfOrNull { it.version } ?: 0) + 1
                println("Migration status: contiguous, next version ${next.toString().padStart(3, '0')}")
            }
        }
        for (problem in scan.problems) println("FAIL migration.sequence: $problem")
        println("SKIP migration.database: ${database.reason}")
    }
    return if (scan.problems.isEmpty()) 0 else 1
}

/** 只读预览所选迁移脚本，报告事务包络、语句数和需人工复核的破坏性操作。 */
internal fun runMigrationPreview(start: Path, command: MigrationPreviewCommand): Int {
    val root = findProjectRoot(start)
    val scan = scanProjectMigrations(root)
    val selected = selectMigrations(scan.scripts, command.selector)
    val database = offlineDatabaseStatus(root, requested = false)
    val formatErrors = scan.problems + selected.flatMap { script ->
        script.analysis.formatErrors.map { "${script.relativePath}: $it" }
    }
    if (command.json) {
        val payload = buildJsonObject {
            put("format", "kotandem-migration-preview")
            put("version", 1)
            put("directories", stringArray(scan.directories))
            put("selector", command.selector?.let { JsonPrimitive(it) } ?: JsonNull)
            put(
                "migrations",
                buildJsonArray { selected.forEach { add(it.previewJson(command.sql)) } },
            )
            put("problems", stringArray(scan.problems))
            put("database", database.toJson())
        }
        println(encodeCliJson(payload))
    } else {
        println("Migration preview: ${selected.size} file(s) from ${scan.directories.joinToString(", ").ifEmpty { "(none)" }}")
        if (selected.isEmpty()) println("No migration scripts found")
        for (script in selected) {
            println("${script.relativePath}  version=${script.version.toString().padStart(3, '0')}  sha256=${script.sha256}")
            println("  statements: ${script.analysis.statements}")
            println(if (script.analysis.envelope) "  format: BEGIN; ... COMMIT; envelope present" else "  format: envelope not validated")
            if (script.analysis.dangers.isEmpty()) {
                println("  dangerous operations: none detected")
            } else {
                for (danger in script.analysis.dangers) println("  WARN dangerous operation: $danger")
            }
            for (error in script.analysis.formatErrors) println("  FAIL format: $error")
            if (command.sql) {
                println("  sql:")
                for (line in script.sql.lineSequence()) println("    $line")
            }
        }
        for (problem in scan.problems) println("FAIL migration.sequence: $problem")
        println("SKIP migration.database: ${database.reason}")
    }
    return if (formatErrors.isEmpty()) 0 else 1
}

private fun selectMigrations(scripts: List<MigrationScript>, selector: String?): List<MigrationScript> {
    if (selector == null) return scripts
    val numeric = selector.toIntOrNull()
    val matched = scripts.filter { script ->
        script.name == selector ||
            script.relativePath == selector ||
            script.relativePath.substringAfterLast('/') == selector ||
            numeric != null && script.version == numeric
    }
    if (matched.isEmpty()) throw CliRuntimeException("No migration matches selector '$selector'")
    if (matched.size > 1) {
        throw CliRuntimeException(
            "Migration selector '$selector' is ambiguous: ${matched.joinToString { it.relativePath }}"
        )
    }
    return matched
}

/** 扫描工程登记的迁移目录；缺目录是合法的空清单，符号链接和无法读取的文件是问题。 */
internal fun scanProjectMigrations(root: Path): MigrationScan {
    val problems = mutableListOf<String>()
    val modules = try {
        moduleDirectories(root)
    } catch (error: IOException) {
        problems.add("cannot list project modules: ${error.message ?: "I/O error"}")
        emptyList()
    }
    val buildText = try {
        Files.readString(root.resolve("build.gradle.kts"))
    } catch (_: IOException) {
        null
    }
    val settingsText = try {
        Files.readString(root.resolve("settings.gradle.kts"))
    } catch (_: IOException) {
        ""
    }
    val registered = linkedSetOf<String>()
    if (buildText != null) {
        val appPackage = try {
            inferApplicationPackage(root, buildText, settingsText, modules)
        } catch (_: CliFailure) {
            null
        }
        for ((module, packageName) in dataRegistrations(buildText, "migrations")) {
            if (module != null) {
                registered.add(module)
            } else if (appPackage != null) {
                modules.firstOrNull { packageName.startsWith("$appPackage.$it.") }?.let { registered.add(it) }
            }
        }
    }
    ("server".takeIf { it in modules } ?: "backend".takeIf { it in modules })?.let { registered.add(it) }
    val directories = mutableListOf<String>()
    val scripts = mutableListOf<MigrationScript>()
    for (module in registered.sorted()) {
        val relativeDirectory = "$module/sql"
        val directory = root.resolve(module).resolve("sql")
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) continue
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory)) {
            problems.add("$relativeDirectory is a symbolic link or not a directory")
            continue
        }
        directories.add(relativeDirectory)
        val names = try {
            Files.list(directory).use { paths ->
                val result = mutableListOf<String>()
                val iterator = paths.iterator()
                while (iterator.hasNext()) {
                    val path = iterator.next()
                    if (path.fileName.toString().endsWith(".sql")) result.add(path.fileName.toString())
                }
                result.sorted()
            }
        } catch (_: IOException) {
            problems.add("cannot list $relativeDirectory")
            continue
        }
        for (name in names) {
            val path = directory.resolve(name)
            val relativePath = "$relativeDirectory/$name"
            val match = migrationFilePattern.matchEntire(name)
            if (match == null) {
                problems.add("$relativePath has an invalid migration filename")
                continue
            }
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) {
                problems.add("$relativePath is a symbolic link or not a regular file")
                continue
            }
            val source = try {
                Files.readString(path)
            } catch (_: IOException) {
                problems.add("$relativePath cannot be read as UTF-8")
                continue
            }
            val normalized = source.replace("\r\n", "\n")
            val analysis = analyzeMigrationSql(normalized)
            val formatErrors = analysis.formatErrors.toMutableList()
            if ('\u0000' in normalized) formatErrors.add("contains a NUL byte")
            if ('\r' in normalized) formatErrors.add("contains a bare carriage return; use LF or CRLF line endings")
            scripts.add(
                MigrationScript(
                    module = module,
                    relativePath = relativePath,
                    version = match.groupValues[1].toInt(),
                    name = match.groupValues[2],
                    bytes = try {
                        Files.size(path)
                    } catch (_: IOException) {
                        normalized.toByteArray(Charsets.UTF_8).size.toLong()
                    },
                    sha256 = sha256Hex(normalized),
                    analysis = analysis.copy(formatErrors = formatErrors),
                    sql = normalized,
                )
            )
        }
    }
    for ((module, moduleScripts) in scripts.groupBy { it.module }) {
        val ordered = moduleScripts.sortedBy { it.version }
        for ((index, script) in ordered.withIndex()) {
            if (script.version != index + 1) {
                problems.add("$module/sql versions are not contiguous from 001")
                break
            }
        }
    }
    return MigrationScan(
        directories = directories,
        scripts = scripts.sortedWith(compareBy({ it.module }, { it.version })),
        problems = problems,
    )
}

/** 解析并静态检查一个迁移脚本；BEGIN/COMMIT 与允许语句规则与生成器保持一致。 */
internal fun analyzeMigrationSql(source: String): MigrationAnalysis {
    val scan = scanSqlStatements(source)
    val errors = scan.errors.toMutableList()
    val statements = scan.statements
    var envelope = false
    if (errors.isEmpty()) {
        if (statements.size < 3 || !statements.first().equals("BEGIN", true) ||
            !statements.last().equals("COMMIT", true)
        ) {
            errors.add("expected BEGIN; ... COMMIT; with at least one body statement")
        } else {
            envelope = true
            val body = statements.subList(1, statements.lastIndex)
            for ((index, statement) in body.withIndex()) {
                if (!allowedMigrationStatement.containsMatchIn(maskSql(statement))) {
                    errors.add("statement ${index + 2}: unsupported migration statement or transaction control")
                }
            }
        }
    }
    return MigrationAnalysis(
        statements = statements.size,
        envelope = envelope,
        formatErrors = errors,
        dangers = detectDangers(statements),
    )
}

/** 分号切分后的 SQL 语句和扫描过程中发现的引号或注释错误。 */
private class SqlScannerResult(val statements: List<String>, val errors: List<String>)

private fun scanSqlStatements(sql: String): SqlScannerResult {
    val statements = mutableListOf<String>()
    val errors = mutableListOf<String>()
    if ('\u0000' in sql) {
        errors.add("contains a NUL byte")
        return SqlScannerResult(statements, errors)
    }
    var start = -1
    var index = 0
    try {
        while (index < sql.length) {
            if (sql[index] == ';') {
                if (start < 0) {
                    errors.add("empty SQL statement")
                } else {
                    statements.add(sql.substring(start, index).trimEnd())
                    start = -1
                }
                index++
                continue
            }
            if (start < 0 && !sql[index].isWhitespace() && !sql.startsWith("--", index) &&
                !sql.startsWith("/*", index)
            ) {
                start = index
            }
            index = sqlTokenEnd(sql, index)
        }
    } catch (error: IllegalArgumentException) {
        errors.add(error.message ?: "invalid SQL")
    }
    if (start >= 0) errors.add("statement is not terminated by ';'")
    if (statements.isEmpty() && errors.isEmpty()) errors.add("no SQL statements found")
    return SqlScannerResult(statements, errors)
}

private fun sqlTokenEnd(sql: String, start: Int): Int {
    var index = start
    val char = sql[index]
    when {
        sql.startsWith("--", index) -> index = sql.indexOf('\n', index).let { if (it < 0) sql.length else it }
        sql.startsWith("/*", index) -> {
            var depth = 1
            index += 2
            while (depth > 0) {
                require(index < sql.length) { "unclosed SQL comment" }
                when {
                    sql.startsWith("/*", index) -> {
                        depth++
                        index += 2
                    }
                    sql.startsWith("*/", index) -> {
                        depth--
                        index += 2
                    }
                    else -> index++
                }
            }
        }
        char == '\'' || char == '"' -> {
            val escaped = char == '\'' && sql.getOrNull(index - 1)?.lowercaseChar() == 'e'
            index++
            while (true) {
                require(index < sql.length) { "unclosed quoted SQL" }
                val current = sql[index++]
                if (escaped && current == '\\') index++
                if (current == char) {
                    if (sql.getOrNull(index) == char) index++ else break
                }
            }
        }
        char == '$' -> {
            val tag = requireNotNull(dollarQuoteTag.matchAt(sql, index)) { "use named SQL parameters" }.value
            val end = sql.indexOf(tag, index + tag.length)
            require(end >= 0) { "unclosed dollar quote" }
            index = end + tag.length
        }
        sql.startsWith("::", index) -> index += 2
        else -> index++
    }
    return index
}

/** 去掉注释和字符串字面量内容，只保留可识别的 SQL 关键字，避免把资料误判为 DDL。 */
private fun maskSql(sql: String): String {
    val result = StringBuilder(sql.length)
    var index = 0
    while (index < sql.length) {
        val char = sql[index]
        when {
            sql.startsWith("--", index) -> index = sql.indexOf('\n', index).let { if (it < 0) sql.length else it }
            sql.startsWith("/*", index) -> {
                var depth = 1
                index += 2
                while (index < sql.length && depth > 0) {
                    when {
                        sql.startsWith("/*", index) -> {
                            depth++
                            index += 2
                        }
                        sql.startsWith("*/", index) -> {
                            depth--
                            index += 2
                        }
                        else -> index++
                    }
                }
                result.append(' ')
            }
            char == '\'' || char == '"' -> {
                val escaped = char == '\'' && sql.getOrNull(index - 1)?.lowercaseChar() == 'e'
                index++
                while (index < sql.length) {
                    val current = sql[index++]
                    if (escaped && current == '\\' && index < sql.length) index++
                    if (current == char) {
                        if (sql.getOrNull(index) == char) index++ else break
                    }
                }
                result.append(' ')
            }
            char == '$' -> {
                val tag = dollarQuoteTag.matchAt(sql, index)?.value
                if (tag == null) {
                    result.append(char)
                    index++
                } else {
                    val end = sql.indexOf(tag, index + tag.length)
                    index = if (end < 0) sql.length else end + tag.length
                    result.append(' ')
                }
            }
            else -> {
                result.append(char)
                index++
            }
        }
    }
    return result.toString()
}

private fun detectDangers(statements: List<String>): List<String> {
    val dangers = mutableListOf<String>()
    val body = if (statements.size >= 2) statements.subList(1, statements.lastIndex) else statements
    for ((offset, statement) in body.withIndex()) {
        val number = offset + 2
        val masked = maskSql(statement).replace(Regex("\\s+"), " ").trim().uppercase()
        if (masked.isEmpty()) continue
        for (match in Regex("\\bDROP\\s+([A-Z]+)").findAll(masked)) {
            dangers.add("DROP ${match.groupValues[1]} (statement $number)")
        }
        if (Regex("\\bTRUNCATE\\b").containsMatchIn(masked)) {
            dangers.add("TRUNCATE (statement $number)")
        }
        if (masked.startsWith("DELETE ") && !Regex("\\bWHERE\\b").containsMatchIn(masked)) {
            dangers.add("DELETE without WHERE (statement $number)")
        }
        if (masked.startsWith("UPDATE ") && !Regex("\\bWHERE\\b").containsMatchIn(masked)) {
            dangers.add("UPDATE without WHERE (statement $number)")
        }
    }
    return dangers
}

private fun sha256Hex(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

private fun stringArray(values: List<String>): kotlinx.serialization.json.JsonArray =
    buildJsonArray { values.forEach { add(JsonPrimitive(it)) } }

private fun MigrationScript.statusJson(): JsonObject = buildJsonObject {
    put("module", module)
    put("path", relativePath)
    put("version", version)
    put("name", name)
    put("bytes", bytes)
    put("sha256", sha256)
    put("statements", analysis.statements)
    put("envelope", analysis.envelope)
}

private fun MigrationScript.previewJson(includeSql: Boolean): JsonObject = buildJsonObject {
    put("module", module)
    put("path", relativePath)
    put("version", version)
    put("name", name)
    put("bytes", bytes)
    put("sha256", sha256)
    put("statements", analysis.statements)
    put("envelope", analysis.envelope)
    put("format_errors", stringArray(analysis.formatErrors))
    put("dangerous_operations", stringArray(analysis.dangers))
    if (includeSql) put("sql", sql)
}
