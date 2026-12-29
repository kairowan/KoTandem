package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

private val templatePlaceholder = Regex("@(?:pkg|name|role)@")
private val migrationName = Regex("([0-9]{3})_([a-z][a-z0-9_]*)\\.sql")

/** 离线诊断入口：不连接数据库或 Redis，不执行 Gradle，只读取文件与当前 JVM 信息。 */
internal fun runDoctor(start: Path, command: DoctorCommand = DoctorCommand()): Int {
    val report = DoctorReport()
    val root = try {
        findProjectRoot(start)
    } catch (error: CliFailure) {
        report.add(CheckStatus.FAIL, "structure", error.message ?: "Not a KoTandem project")
        emitDoctorReport(report, command.json)
        return 1
    }
    val manifest = readProjectManifest(root)
    val settingsText = readOrReport(root, "settings.gradle.kts", report)
    checkSdk(root, manifest.sdkMode, settingsText, report)
    checkJava(report)
    checkWrapper(root, report)
    val buildText = readOrReport(root, "build.gradle.kts", report)
    var modules = emptyList<String>()
    try {
        modules = moduleDirectories(root)
    } catch (error: IOException) {
        report.add(CheckStatus.FAIL, "structure", "Cannot list project modules: ${error.message ?: "I/O error"}")
    }
    val serverModule = "server".takeIf { it in modules } ?: "backend".takeIf { it in modules }
    var appPackage: String? = null
    if (buildText != null && settingsText != null) {
        val problems = mutableListOf<String>()
        if ("io.kotandem" !in buildText && "io.github.kairowan.kotandem" !in buildText) {
            problems.add("build.gradle.kts does not apply the KoTandem plugin")
        }
        if (manifest.sdkMode == SdkMode.LOCAL && ".kotandem-home" !in settingsText && "KOTANDEM_HOME" !in settingsText) {
            problems.add("settings.gradle.kts does not resolve the SDK from KOTANDEM_HOME or .kotandem-home")
        }
        if (modules.isEmpty()) problems.add("no Gradle modules with a src directory were found")
        if (serverModule == null) problems.add("no server or backend module was found")
        if ("contract" !in modules) report.add(CheckStatus.WARN, "structure", "contract module is absent; feature generation needs it")
        if ("client" !in modules) report.add(CheckStatus.WARN, "structure", "client module is absent; feature generation needs it")
        if (serverModule != null && !Files.isDirectory(root.resolve(serverModule).resolve("src/commonMain/kotlin"))) {
            problems.add(":$serverModule is missing src/commonMain/kotlin")
        }
        kotlinDelimiterProblem(buildText)?.let { problems.add("build.gradle.kts: $it") }
        kotlinDelimiterProblem(settingsText)?.let { problems.add("settings.gradle.kts: $it") }
        val leak = countTemplatePlaceholders(root, modules)
        if (leak > 0) problems.add("template placeholders remain in $leak source/build file(s)")
        if (!Regex("(?m)^[ \\t]*kotandem[ \\t]*\\{").containsMatchIn(buildText)) {
            report.add(CheckStatus.WARN, "structure", "build.gradle.kts has no kotandem { ... } wiring block")
        }
        if (problems.isEmpty()) {
            report.add(CheckStatus.PASS, "structure", "modules: ${modules.joinToString()}")
        } else {
            report.add(CheckStatus.FAIL, "structure", problems.joinToString("; "))
        }
        appPackage = try {
            inferApplicationPackage(root, buildText, settingsText, modules)
        } catch (error: CliFailure) {
            report.add(CheckStatus.WARN, "package", error.message ?: "Cannot infer the application package")
            null
        }
        if (appPackage != null) report.add(CheckStatus.PASS, "package", appPackage)
        report.add(CheckStatus.SKIP, "build-validation", "Full Gradle/Kotlin compilation is not run by the offline doctor")
    } else {
        report.add(CheckStatus.FAIL, "structure", "Cannot read build.gradle.kts and settings.gradle.kts")
    }
    checkConfigs(root, manifest.clientKind, report)
    checkGeneratedSources(root, modules, report)
    checkSql(root, modules, serverModule, appPackage, buildText, report)
    checkContractBaselines(root, report)
    if (command.database) checkDatabasePreflight(root, report)
    report.add(
        CheckStatus.SKIP,
        "runtime-connectivity",
        "No database or Redis connection was attempted; runtime config preflight is a separate command",
    )
    emitDoctorReport(report, command.json)
    return if (report.failed()) 1 else 0
}

private fun emitDoctorReport(report: DoctorReport, json: Boolean) {
    if (json) println(encodeCliJson(report.toJson()))
    else report.print()
}

private fun readOrReport(root: Path, relative: String, report: DoctorReport): String? {
    val path = root.resolve(relative)
    if (!Files.isRegularFile(path)) {
        report.add(CheckStatus.FAIL, "structure", "missing $relative")
        return null
    }
    return try {
        Files.readString(path)
    } catch (error: IOException) {
        report.add(CheckStatus.FAIL, "structure", "cannot read $relative: ${error.message ?: "I/O error"}")
        null
    }
}

private fun checkSdk(root: Path, sdkMode: SdkMode, settingsText: String?, report: DoctorReport) {
    if (sdkMode == SdkMode.MAVEN) {
        val resolution = if (settingsText?.contains("KOTANDEM_HOME") == true) inspectSdk(root) else null
        if (resolution?.selected != null && resolution.problems.isEmpty()) {
            report.add(CheckStatus.PASS, "sdk", "maven mode configured (local plugin fallback available via ${resolution.source})")
        } else {
            report.add(CheckStatus.PASS, "sdk", "maven mode configured (dependencies resolved from Maven/BOM)")
        }
        return
    }
    val resolution = inspectSdk(root)
    if (resolution.selected != null && resolution.problems.isEmpty()) {
        report.add(CheckStatus.PASS, "sdk", "resolved from ${resolution.source}: ${resolution.selected}")
    } else {
        val detail = resolution.problems.joinToString("; ").ifEmpty { "SDK could not be resolved" }
        report.add(CheckStatus.FAIL, "sdk", detail)
    }
    for (warning in resolution.warnings) report.add(CheckStatus.WARN, "sdk", warning)
}

private fun checkJava(report: DoctorReport) {
    val specification = System.getProperty("java.specification.version").orEmpty()
    val major = if (specification.startsWith("1.")) {
        specification.substringAfter("1.").substringBefore('.').toIntOrNull()
    } else specification.substringBefore('.').toIntOrNull()
    val version = System.getProperty("java.version").orEmpty().ifEmpty { "unknown" }
    when {
        major == null -> report.add(CheckStatus.WARN, "java", "Cannot parse Java version; need 17+")
        major < 17 -> report.add(CheckStatus.FAIL, "java", "Java $version is older than the required 17+")
        else -> report.add(CheckStatus.PASS, "java", "Java $version (17+ required)")
    }
}

private fun checkWrapper(root: Path, report: DoctorReport) {
    val required = listOf(
        "gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar",
        "gradle/wrapper/gradle-wrapper.properties", "gradle/libs.versions.toml", "tools/standards.gradle.kts",
    )
    val missing = required.filterNot { Files.isRegularFile(root.resolve(it)) }
    val problems = mutableListOf<String>()
    if (missing.isNotEmpty()) problems.add("missing wrapper files: ${missing.joinToString()}")
    val windows = System.getProperty("os.name").lowercase().startsWith("windows")
    if (!windows && Files.isRegularFile(root.resolve("gradlew")) && !Files.isExecutable(root.resolve("gradlew"))) {
        problems.add("gradlew is not executable")
    }
    if (problems.isEmpty()) report.add(CheckStatus.PASS, "gradle-wrapper", "wrapper scripts, jar, properties, catalog and standards script are present")
    else report.add(CheckStatus.FAIL, "gradle-wrapper", problems.joinToString("; "))
}

private fun countTemplatePlaceholders(root: Path, modules: List<String>): Int {
    val candidates = mutableListOf(root.resolve("build.gradle.kts"), root.resolve("settings.gradle.kts"))
    for (module in modules) {
        val source = root.resolve(module).resolve("src")
        if (!Files.isDirectory(source)) continue
        try {
            Files.walk(source).use { paths ->
                val iterator = paths.iterator()
                while (iterator.hasNext()) {
                    val file = iterator.next()
                    val name = file.fileName.toString()
                    if (Files.isRegularFile(file) && (name.endsWith(".kt") || name.endsWith(".kts"))) {
                        candidates.add(file)
                    }
                }
            }
        } catch (_: IOException) {
            // The structure check reports the file-level failures separately.
        }
    }
    var count = 0
    for (file in candidates) {
        val text = try {
            Files.readString(file)
        } catch (_: IOException) {
            continue
        }
        if (templatePlaceholder.containsMatchIn(text)) count++
    }
    return count
}

private fun checkConfigs(root: Path, clientKind: ClientKind, report: DoctorReport) {
    val configDir = root.resolve("config")
    if (!Files.isDirectory(configDir)) {
        report.add(CheckStatus.WARN, "config", "config directory is absent; only environment or --config modes are available")
        return
    }
    val files = try {
        Files.list(configDir).use { paths ->
            val result = mutableListOf<Path>()
            val iterator = paths.iterator()
            while (iterator.hasNext()) {
                val path = iterator.next()
                if (Files.isRegularFile(path)) result.add(path)
            }
            result.sortedBy { it.fileName.toString() }
        }
    } catch (error: IOException) {
        report.add(CheckStatus.FAIL, "config", "cannot list config directory: ${error.message ?: "I/O error"}")
        return
    }
    var foundPrimaryApplication = false
    var foundPrimaryClient = false
    for (file in files) {
        val name = file.fileName.toString()
        val kind = when {
            name.startsWith("application") && (name.endsWith(".yaml") || name.endsWith(".yml") || name.endsWith(".json")) -> "application"
            name.startsWith("client") && (name.endsWith(".yaml") || name.endsWith(".yml") || name.endsWith(".json")) -> "client"
            else -> continue
        }
        if (name.endsWith(".example.yaml") || name.endsWith(".example.yml") || ".example." in name) continue
        if (name == "application.yaml" || name == "application.yml") foundPrimaryApplication = true
        if (name == "client.yaml" || name == "client.yml") foundPrimaryClient = true
        if (name.endsWith(".json")) {
            report.add(CheckStatus.SKIP, "config:$name", "JSON configuration validation is not implemented offline; skipped")
            continue
        }
        if (file.toFile().length() > 262_144L) {
            report.add(CheckStatus.FAIL, "config:$name", "file exceeds the 256 KiB configuration limit")
            continue
        }
        val text = try {
            Files.readString(file)
        } catch (_: IOException) {
            report.add(CheckStatus.FAIL, "config:$name", "cannot read configuration as UTF-8")
            continue
        }
        val validation = validateConfig(text, kind)
        when {
            validation.errors.isNotEmpty() -> report.add(
                CheckStatus.FAIL, "config:$name", validation.errors.joinToString("; ")
            )
            validation.warnings.isNotEmpty() -> report.add(
                CheckStatus.WARN, "config:$name", validation.warnings.joinToString("; ")
            )
            validation.skipped.isNotEmpty() -> report.add(
                CheckStatus.SKIP, "config:$name", validation.skipped.joinToString("; ")
            )
            else -> report.add(CheckStatus.PASS, "config:$name", "basic YAML structure and known keys passed")
        }
        for (skipped in validation.skipped) {
            if (validation.errors.isNotEmpty() || validation.warnings.isNotEmpty()) {
                report.add(CheckStatus.SKIP, "config:$name", "partial: $skipped")
            }
        }
    }
    if (!foundPrimaryApplication) {
        report.add(CheckStatus.WARN, "config", "no config/application.yaml or application.yml found")
    }
    if (!foundPrimaryClient && clientKind == ClientKind.NATIVE_CLI) {
        report.add(CheckStatus.WARN, "config", "no config/client.yaml or client.yml found")
    }
    report.add(
        CheckStatus.SKIP,
        "config.full-validation",
        "Kaml grammar details, environment overlays and runtime precedence are not fully validated offline",
    )
}

private fun checkGeneratedSources(root: Path, modules: List<String>, report: DoctorReport) {
    val directories = mutableListOf<Path>()
    val rootGenerated = root.resolve("build/generated/kotandem")
    if (Files.exists(rootGenerated, LinkOption.NOFOLLOW_LINKS)) directories.add(rootGenerated)
    for (module in modules) {
        val path = root.resolve(module).resolve("build/generated/kotandem")
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) directories.add(path)
    }
    if (directories.isEmpty()) {
        report.add(CheckStatus.WARN, "generated-sources", "no build/generated/kotandem directories found; run ./build.sh")
        return
    }
    for (directory in directories) {
        val relative = root.relativize(directory).toString().replace('\\', '/')
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory)) {
            report.add(CheckStatus.FAIL, "generated-sources", "$relative is a symlink or not a directory")
            continue
        }
        val files = try {
            Files.walk(directory).use { paths ->
                val iterator = paths.iterator()
                var count = 0
                while (iterator.hasNext()) {
                    val path = iterator.next()
                    if (Files.isRegularFile(path) && path.fileName.toString().endsWith(".kt")) count++
                }
                count
            }
        } catch (error: IOException) {
            report.add(CheckStatus.WARN, "generated-sources", "cannot count generated sources in $relative")
            continue
        }
        if (files == 0) report.add(CheckStatus.WARN, "generated-sources", "$relative exists but has no generated Kotlin files")
        else report.add(CheckStatus.PASS, "generated-sources", "$relative: $files generated Kotlin file(s)")
    }
}

private fun checkSql(
    root: Path,
    modules: List<String>,
    serverModule: String?,
    appPackage: String?,
    buildText: String?,
    report: DoctorReport,
) {
    val registered = mutableSetOf<String>()
    val packages = mutableListOf<String>()
    if (buildText != null) {
        for ((module, packageName) in dataRegistrations(buildText, "migrations")) {
            packages.add(packageName)
            if (module != null) {
                registered.add(module)
            } else if (appPackage != null) {
                modules.firstOrNull { packageName.startsWith("$appPackage.$it.") }?.let { registered.add(it) }
            }
        }
    }
    serverModule?.let { registered.add(it) }
    val sqlDirectories = registered.map { it to root.resolve(it).resolve("sql") }.filter { (module, path) ->
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (packages.isNotEmpty() && modules.isNotEmpty()) {
                report.add(CheckStatus.WARN, "sql", ":$module has no sql directory yet")
            }
            false
        } else true
    }
    if (sqlDirectories.isEmpty()) {
        if (packages.isNotEmpty()) report.add(CheckStatus.FAIL, "sql", "migrations are registered but no module sql directory exists")
        else report.add(CheckStatus.SKIP, "sql", "no migrations directory or registration configured")
        return
    }
    var anySequence = false
    for ((module, directory) in sqlDirectories) {
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory)) {
            report.add(CheckStatus.FAIL, "sql", ":$module/sql is a symlink or not a directory")
            continue
        }
        val names = try {
            Files.list(directory).use { paths ->
                val result = mutableListOf<String>()
                val iterator = paths.iterator()
                while (iterator.hasNext()) {
                    val path = iterator.next()
                    if (!path.fileName.toString().endsWith(".sql")) continue
                    if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) {
                        report.add(CheckStatus.FAIL, "sql", ":$module/sql contains a symbolic link or non-file SQL entry")
                        continue
                    }
                    result.add(path.fileName.toString())
                }
                result.sorted()
            }
        } catch (error: IOException) {
            report.add(CheckStatus.FAIL, "sql", "cannot list :$module/sql")
            continue
        }
        if (names.isEmpty()) {
            report.add(CheckStatus.WARN, "sql", ":$module/sql has no .sql migration files")
            continue
        }
        anySequence = true
        val versions = mutableListOf<Int>()
        var problem: String? = null
        for (name in names) {
            val match = migrationName.matchEntire(name)
            if (match == null) {
                problem = ":$module/sql has invalid migration filename $name"
                break
            }
            versions.add(match.groupValues[1].toInt())
        }
        if (problem == null) {
            for ((index, version) in versions.sorted().withIndex()) {
                if (version != index + 1) {
                    problem = ":$module/sql versions are not contiguous from 001"
                    break
                }
            }
        }
        if (problem != null) report.add(CheckStatus.FAIL, "sql", problem)
        else report.add(CheckStatus.PASS, "sql", ":$module/sql: ${versions.size} file(s), versions 001..${versions.size.toString().padStart(3, '0')}")
    }
    if (anySequence) {
        report.add(
            CheckStatus.SKIP,
            "sql.content-validation",
            "Transaction markers and allowed SQL statements are validated by the Gradle migration generator, not this doctor",
        )
    }
}

private fun checkContractBaselines(root: Path, report: DoctorReport) {
    val baselines = mutableListOf<Path>()
    try {
        Files.walk(root, 4).use { paths ->
            val iterator = paths.iterator()
            while (iterator.hasNext()) {
                val path = iterator.next()
                if (!Files.isRegularFile(path) || path.fileName.toString() != "contract.json") continue
                val relative = root.relativize(path).toString().replace('\\', '/')
                val segments = relative.split('/')
                if (segments.any { it == "build" || it.startsWith(".") }) continue
                baselines.add(path)
            }
        }
    } catch (_: IOException) {
        report.add(CheckStatus.WARN, "contract-manifest", "cannot scan for contract.json baselines")
    }
    if (baselines.isEmpty()) {
        report.add(CheckStatus.WARN, "contract-manifest", "no contract.json baseline found (the init template does not create one)")
        report.add(CheckStatus.SKIP, "contract.compatibility", "No baseline is configured; compatibility checking is skipped")
        return
    }
    for (baseline in baselines) {
        val relative = root.relativize(baseline).toString().replace('\\', '/')
        val text = try {
            if (baseline.toFile().length() > 4_194_304L) {
                report.add(CheckStatus.FAIL, "contract-manifest", "$relative is larger than 4 MiB")
                continue
            }
            Files.readString(baseline).trim()
        } catch (_: IOException) {
            report.add(CheckStatus.FAIL, "contract-manifest", "cannot read $relative")
            continue
        }
        if (text.length < 2 || !text.startsWith("{") || !text.endsWith("}")) {
            report.add(CheckStatus.FAIL, "contract-manifest", "$relative is not a JSON object")
        } else {
            report.add(CheckStatus.PASS, "contract-manifest", "$relative is present")
        }
    }
    report.add(
        CheckStatus.SKIP,
        "contract.compatibility",
        "Full contract manifest comparison needs the JVM Gradle task; skipped",
    )
}
