package io.kotandem.cli.project

import java.nio.file.Files
import java.nio.file.Path

private val migrationFile = Regex("([0-9]{3})_([a-z][a-z0-9_]*)\\.sql")

/** 校验 SQL 版本连续性后，规划下一个三位版本号的事务迁移脚本。 */
internal fun planMigration(
    project: KoTandemProject,
    name: String,
    buildOverride: String? = null,
    moduleBuildOverride: String? = null,
    contentOverride: String? = null,
): GenerationPlan {
    if (!validMigrationName(name)) throw CliUsageException("Invalid migration name")
    val module = project.serverModule
    val sqlRelative = "$module/sql"
    val sqlDirectory = resolveSafe(project.root, sqlRelative)
    if (Files.exists(sqlDirectory) && !Files.isDirectory(sqlDirectory)) {
        throw CliRuntimeException("Migration target is not a directory: $sqlRelative")
    }
    val existing = existingMigrations(sqlDirectory)
    val duplicate = existing.firstOrNull { it.second == name }
    if (duplicate != null) {
        throw CliRuntimeException("Migration name '$name' already exists as ${duplicate.third}; refusing to allocate another version")
    }
    val next = existing.size + 1
    if (next > 999) throw CliRuntimeException("Migration versions are exhausted at three digits")
    val file = "${next.toString().padStart(3, '0')}_$name.sql"
    val path = "$sqlRelative/$file"
    if (readExisting(project.root, path) != null) {
        throw CliRuntimeException("Refusing to overwrite existing migration: $path")
    }
    val buildOriginal = buildOverride ?: readExisting(project.root, "build.gradle.kts")
        ?: throw CliRuntimeException("Missing build.gradle.kts")
    val defaultPackage = "${project.appPackage}.$module.migration"
    val registrations = dataRegistrations(buildOriginal, "migrations")
    val related = registrations.filter { it.second == defaultPackage || it.first == module }
    val choices = related.map { it.second }.distinct()
    if (choices.size > 1) {
        throw CliRuntimeException("Multiple migration packages are registered for :$module; resolve them before generating")
    }
    val migrationPackage = choices.singleOrNull() ?: defaultPackage
    if (!validPackage(migrationPackage) || !migrationPackage.startsWith("${project.appPackage}.$module.")) {
        throw CliRuntimeException("Migration package does not follow <app>.<module>.<responsibility>: $migrationPackage")
    }
    var build = buildOriginal
    val moduleBuildPath = "$module/build.gradle.kts"
    val moduleBuildOriginal = moduleBuildOverride ?: readExisting(project.root, moduleBuildPath)
    var moduleBuild = moduleBuildOriginal
    val usesAutoDiscovery = Regex("\\bapplication\\s*\\(").containsMatchIn(build)
    if (!usesAutoDiscovery && registrations.none { it.second == migrationPackage }) {
        val serverLet = findServerLetBlock(build, module)
        build = if (serverLet != null) {
            appendToBlock(build, serverLet.second, "migrations($module, \"$migrationPackage\")")
        } else {
            val (_, close) = kotandemBlock(build)
            appendToBlock(build, close, "migrations(project(\":$module\"), \"$migrationPackage\")")
        }
    }
    if (!hasKotandemDataDependency(project.root, module, build, moduleBuild)) {
        val version = Regex("\\bsdkVersion\\s*=\\s*\"([A-Za-z0-9_.+-]+)\"").find(build)?.groupValues?.get(1)
            ?: throw CliRuntimeException(
                "Add io.kotandem:kotandem-data to the :$module commonMain dependencies and rerun " +
                    "(sdkVersion was not found in build.gradle.kts)"
            )
        if (moduleBuild != null) {
            moduleBuild = insertModuleDataDependency(moduleBuild, version)
        } else {
            build = insertDataDependency(build, module, version)
        }
    }
    val content = contentOverride ?: template("Migration.sql", mapOf("name" to name, "schema" to "kotandem"))
    val files = mutableListOf(PlannedFile(path, content))
    if (build != buildOriginal) files.add(PlannedFile("build.gradle.kts", build, buildOriginal))
    if (moduleBuild != null && moduleBuildOriginal != null && moduleBuild != moduleBuildOriginal) {
        files.add(PlannedFile(moduleBuildPath, moduleBuild, moduleBuildOriginal))
    }
    val suffix = module.replaceFirstChar { it.uppercaseChar() }
    val nextSteps = mutableListOf("./build.sh")
    hostTargetOrNull()?.let { nextSteps.add("./gradlew -PkoTarget=$it generate${suffix}Migrations") }
    return GenerationPlan(
        files = files,
        nextSteps = nextSteps,
        notes = listOf(
            "Created $file with BEGIN; ... COMMIT; and a safe CREATE SCHEMA placeholder. Replace it with the reviewed SQL.",
            "Migrations run only through the application's explicit migration command after an isolated review.",
        ),
    )
}

private fun existingMigrations(directory: Path): List<Triple<Int, String, String>> {
    if (!Files.isDirectory(directory)) return emptyList()
    val names = mutableListOf<String>()
    Files.list(directory).use { paths ->
        val iterator = paths.iterator()
        while (iterator.hasNext()) {
            val path = iterator.next()
            val fileName = path.fileName.toString()
            if (!fileName.endsWith(".sql")) continue
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) {
                throw CliRuntimeException("Refusing symbolic link or non-file migration: $fileName")
            }
            names.add(fileName)
        }
    }
    val parsed = mutableListOf<Triple<Int, String, String>>()
    for (fileName in names.sorted()) {
        val match = migrationFile.matchEntire(fileName)
            ?: throw CliRuntimeException("Invalid migration filename: $fileName")
        val version = match.groupValues[1].toInt()
        parsed.add(Triple(version, match.groupValues[2], fileName))
    }
    for ((index, item) in parsed.withIndex()) {
        if (item.first != index + 1) {
            throw CliRuntimeException("Migration versions must be contiguous from 001; found ${item.third}")
        }
    }
    return parsed
}

private fun hasKotandemDataDependency(root: Path, module: String, buildText: String, moduleBuildText: String?): Boolean {
    val dependency = Regex("\\b(?:implementation|api|compileOnly)\\s*\\([^\\n)]*kotandem-data")
    if (dependency.containsMatchIn(buildText)) return true
    val moduleBuild = moduleBuildText ?: try {
        readExisting(root, "$module/build.gradle.kts")
    } catch (_: CliFailure) {
        null
    } ?: return false
    return dependency.containsMatchIn(moduleBuild)
}
