package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** 规划实体与仓储接口文件，并补齐 repositories 注册和 kotandem-data 依赖。 */
internal fun planRepository(
    project: KoTandemProject,
    name: String,
    buildOverride: String? = null,
    moduleBuildOverride: String? = null,
): GenerationPlan {
    if (!validRepositoryName(name)) throw CliUsageException("Invalid repository name")
    val module = project.serverModule
    val base = project.appPackage.replace('.', '/')
    val moduleKotlin = "$module/src/commonMain/kotlin"
    if (!Files.isDirectory(resolveSafe(project.root, moduleKotlin))) {
        throw CliRuntimeException("Project does not have the expected Kotandem source directory: $moduleKotlin")
    }
    if (!Files.isDirectory(resolveSafe(project.root, "$moduleKotlin/$base"))) {
        throw CliRuntimeException("Application package directory does not exist: $moduleKotlin/$base")
    }
    val buildOriginal = buildOverride ?: readExisting(project.root, "build.gradle.kts")
        ?: throw CliRuntimeException("Missing build.gradle.kts")
    val defaultPackage = "${project.appPackage}.$module.persistence"
    val registrations = dataRegistrations(buildOriginal, "repositories")
    val related = registrations.filter { it.second == defaultPackage || it.first == module }
    val choices = related.map { it.second }.distinct()
    if (choices.size > 1) {
        throw CliRuntimeException("Multiple repositories packages are registered for :$module; resolve them before generating")
    }
    val persistencePackage = choices.singleOrNull() ?: defaultPackage
    if (!validPackage(persistencePackage) || !persistencePackage.startsWith("${project.appPackage}.$module.")) {
        throw CliRuntimeException("Persistence package does not follow <app>.<module>.<responsibility>: $persistencePackage")
    }
    val packagePath = persistencePackage.replace('.', '/')
    val persistenceRelative = "$moduleKotlin/$packagePath"
    val persistenceDirectory = resolveSafe(project.root, persistenceRelative)
    if (Files.exists(persistenceDirectory) && !Files.isDirectory(persistenceDirectory)) {
        throw CliRuntimeException("Persistence target is not a directory: $persistenceRelative")
    }
    val schema = detectSchema(persistenceDirectory)
    val table = tableName(name)
    if (!Regex("[a-z][a-z0-9_]{0,62}").matches(table)) {
        throw CliRuntimeException("Cannot derive a safe SQL table name from $name")
    }
    val entityPath = "$persistenceRelative/${name}Entity.kt"
    val repositoryPath = "$persistenceRelative/${name}Repository.kt"
    val entity = template(
        "RepositoryEntity.kt",
        mapOf("pkg" to persistencePackage, "Name" to name, "table" to table, "schema" to schema),
    )
    val repository = template(
        "RepositoryInterface.kt",
        mapOf("pkg" to persistencePackage, "Name" to name, "table" to table),
    )
    for ((path, content) in listOf(entityPath to entity, repositoryPath to repository)) {
        val existing = readExisting(project.root, path)
        if (existing != null && existing != content) {
            throw CliRuntimeException("Refusing to overwrite existing file: $path")
        }
    }
    var build = buildOriginal
    val moduleBuildPath = "$module/build.gradle.kts"
    val moduleBuildOriginal = moduleBuildOverride ?: readExisting(project.root, moduleBuildPath)
    var moduleBuild = moduleBuildOriginal
    val usesAutoDiscovery = Regex("\\bapplication\\s*\\(").containsMatchIn(build)
    if (!usesAutoDiscovery && registrations.none { it.second == persistencePackage }) {
        val serverLet = findServerLetBlock(build, module)
        build = if (serverLet != null) {
            appendToBlock(build, serverLet.second, "repositories($module, \"$persistencePackage\")")
        } else {
            val (_, close) = kotandemBlock(build)
            appendToBlock(build, close, "repositories(project(\":$module\"), \"$persistencePackage\")")
        }
    }
    if (!hasDataDependency(project.root, module, build, moduleBuild)) {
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
    val files = mutableListOf(
        PlannedFile(entityPath, entity),
        PlannedFile(repositoryPath, repository),
    )
    if (build != buildOriginal) files.add(PlannedFile("build.gradle.kts", build, buildOriginal))
    if (moduleBuild != null && moduleBuildOriginal != null && moduleBuild != moduleBuildOriginal) {
        files.add(PlannedFile(moduleBuildPath, moduleBuild, moduleBuildOriginal))
    }
    val suffix = module.replaceFirstChar { it.uppercaseChar() }
    val next = mutableListOf("./build.sh")
    hostTargetOrNull()?.let { next.add("./gradlew -PkoTarget=$it generate${suffix}Repositories") }
    return GenerationPlan(
        files = files,
        nextSteps = next,
        notes = listOf(
            "Entity fields are the safe defaults @Id id: String and @Writable name: String.",
            "Table mapping: $schema.$table in package $persistencePackage. Add real columns and SQL migrations separately.",
        ),
    )
}

internal fun tableName(typeName: String): String {
    val base = snakeCase(typeName)
    return when {
        base.endsWith("s") || base.endsWith("x") || base.endsWith("z") ||
            base.endsWith("ch") || base.endsWith("sh") -> base + "es"
        base.endsWith("y") && base.length >= 2 && base[base.length - 2] !in "aeiou" ->
            base.dropLast(1) + "ies"
        else -> base + "s"
    }
}

private fun hasDataDependency(root: Path, module: String, buildText: String, moduleBuildText: String?): Boolean {
    val dependency = Regex("\\b(?:implementation|api|compileOnly)\\s*\\([^\\n)]*kotandem-data")
    if (dependency.containsMatchIn(buildText)) return true
    val moduleBuild = moduleBuildText ?: try {
        readExisting(root, "$module/build.gradle.kts")
    } catch (_: CliFailure) {
        null
    } ?: return false
    return dependency.containsMatchIn(moduleBuild)
}

internal fun detectSchema(directory: Path): String {
    if (!Files.isDirectory(directory)) return "kotandem"
    val schemas = linkedSetOf<String>()
    try {
        Files.list(directory).use { paths ->
            val iterator = paths.iterator()
            while (iterator.hasNext()) {
                val file = iterator.next()
                if (!Files.isRegularFile(file) || !file.fileName.toString().endsWith(".kt")) continue
                val text = try {
                    Files.readString(file)
                } catch (_: IOException) {
                    continue
                }
                for (match in Regex("@Entity\\s*\\(([^)]*)\\)").findAll(text)) {
                    val arguments = match.groupValues[1]
                    val named = Regex("\\bschema\\s*=\\s*\"([^\"]+)\"").find(arguments)?.groupValues?.get(1)
                    val literals = Regex("\"([^\"]+)\"").findAll(arguments).map { it.groupValues[1] }.toList()
                    val value = named ?: literals.getOrNull(1) ?: continue
                    if (Regex("[a-z][a-z0-9_]{0,62}").matches(value)) schemas.add(value)
                }
            }
        }
    } catch (_: IOException) {
        return "kotandem"
    }
    return schemas.singleOrNull() ?: "kotandem"
}
