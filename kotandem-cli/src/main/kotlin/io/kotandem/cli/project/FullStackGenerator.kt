package io.kotandem.cli.project

import java.nio.file.Files

/**
 * 规划全栈纵向切片：契约、服务端实现与路由/DI 接线、实体与仓储、建表 SQL 迁移、KMP 客户端门面与测试。
 */
internal fun planFullFeature(project: KoTandemProject, name: String, http: Boolean = false): GenerationPlan {
    val type = name.replaceFirstChar { it.uppercaseChar() }
    val table = tableName(type)
    val rootBuildOriginal = readExisting(project.root, "build.gradle.kts")
        ?: throw CliRuntimeException("Missing build.gradle.kts")
    val serverModuleBuildPath = "${project.serverModule}/build.gradle.kts"
    val serverModuleBuildOriginal = readExisting(project.root, serverModuleBuildPath)

    val featurePlan = planFeature(project, name, http = http, repositoryBacked = true)
    val afterFeatureBuild = featurePlan.contentAt("build.gradle.kts") ?: rootBuildOriginal
    val repoPlan = planRepository(
        project = project,
        name = type,
        buildOverride = afterFeatureBuild,
        moduleBuildOverride = serverModuleBuildOriginal,
    )
    val afterRepoBuild = repoPlan.contentAt("build.gradle.kts") ?: afterFeatureBuild
    val afterRepoModuleBuild = repoPlan.contentAt(serverModuleBuildPath) ?: serverModuleBuildOriginal

    val persistenceDir = resolveSafe(
        project.root,
        "${project.serverModule}/src/commonMain/kotlin/${project.appPackage.replace('.', '/')}/${project.serverModule}/persistence",
    )
    val schema = detectSchema(persistenceDir)
    val qualifiedTable = if (schema == "main") table else "$schema.$table"
    val migrationName = "create_$table"
    val migrationContent = template(
        "FeatureMigration.sql",
        mapOf("name" to migrationName, "table" to table, "qualifiedTable" to qualifiedTable),
    )
    val migrationPlan = planMigration(
        project = project,
        name = migrationName,
        buildOverride = afterRepoBuild,
        moduleBuildOverride = afterRepoModuleBuild,
        contentOverride = migrationContent,
    )
    val finalBuild = migrationPlan.contentAt("build.gradle.kts") ?: afterRepoBuild
    val finalModuleBuild = migrationPlan.contentAt(serverModuleBuildPath) ?: afterRepoModuleBuild

    val files = (featurePlan.files + repoPlan.files + migrationPlan.files)
        .filterNot { it.relativePath == "build.gradle.kts" || it.relativePath == serverModuleBuildPath }
        .toMutableList()
    val kmpShared = isKmpSharedClient(project)
    val offlineEnabled = kmpShared && hasOfflineClientSupport(project)
    if (kmpShared) files.addAll(buildClientFiles(project, name, offline = offlineEnabled))
    files.add(buildServerTestFile(project, name, repositoryBacked = true))

    if (finalBuild != rootBuildOriginal) {
        files.add(PlannedFile("build.gradle.kts", finalBuild, rootBuildOriginal))
    }
    if (serverModuleBuildOriginal != null && finalModuleBuild != null && finalModuleBuild != serverModuleBuildOriginal) {
        files.add(PlannedFile(serverModuleBuildPath, finalModuleBuild, serverModuleBuildOriginal))
    }

    val notes = mutableListOf(
        "Only get$type is exposed. The default repository starts empty and stores records in memory.",
        "Review the migration and inject Generated${type}Repository(database) to use persistent storage.",
        "Generated full-stack slice for '$name': contract API/DTO, server service/repository/SQL migration, and tests.",
    )
    if (kmpShared) {
        notes.add(
            if (offlineEnabled) {
                "Generated offline-capable KMP client facade (${type}Client) with OfflineRepository + OfflineWriteQueue."
            } else {
                "Generated KMP shared client facade (${type}Client) wrapping Remote${type}Api."
            },
        )
    } else {
        notes.add("Client module uses native-cli layout; skipped KMP shared client facade.")
    }
    return GenerationPlan(
        files = files,
        nextSteps = listOf(if (kmpShared) "./build.sh fast" else "./build.sh"),
        notes = notes,
    )
}

private fun GenerationPlan.contentAt(path: String): String? = files.singleOrNull { it.relativePath == path }?.content

/** 为现有功能在 KMP 客户端模块中生成离线缓存与离线写队列门面及测试。 */
internal fun planOfflineClient(project: KoTandemProject, name: String): GenerationPlan {
    if (!isKmpSharedClient(project)) {
        throw CliRuntimeException(
            "Offline client generation requires a KMP shared :client module (init with --preset kmp-mobile or --preset fullstack)"
        )
    }
    if (!hasOfflineClientSupport(project)) {
        throw CliRuntimeException(
            "Client module does not declare io.kotandem:kotandem-offline; initialize with --offline or add kotandem-offline to client/build.gradle.kts"
        )
    }
    val type = name.replaceFirstChar { it.uppercaseChar() }
    val contractApiPath = "${project.contractModule}/src/commonMain/kotlin/${project.appPackage.replace('.', '/')}/contract/api/${type}Api.kt"
    if (project.contractModule == null || !Files.isRegularFile(resolveSafe(project.root, contractApiPath))) {
        throw CliRuntimeException(
            "Missing contract API $contractApiPath; run 'kotandem generate feature $name' first"
        )
    }
    val files = buildClientFiles(project, name, offline = true)
    return GenerationPlan(
        files = files,
        nextSteps = listOf("./build.sh test"),
        notes = listOf(
            "Generated ${type}Client with OfflineRepository and OfflineWriteQueue plus ${type}ClientTest.",
            "Android hosts using :android can pass RoomLocalStore into ${type}Client(..., store = localStore).",
        ),
    )
}

/** 为现有功能生成服务端与共享客户端单元测试骨架。 */
internal fun planFeatureTests(project: KoTandemProject, name: String): GenerationPlan {
    val type = name.replaceFirstChar { it.uppercaseChar() }
    val base = project.appPackage.replace('.', '/')
    val servicePath = "${project.serverModule}/src/commonMain/kotlin/$base/${project.serverModule}/service/${type}Service.kt"
    if (!Files.isRegularFile(resolveSafe(project.root, servicePath))) {
        throw CliRuntimeException(
            "Missing server service $servicePath; run 'kotandem generate feature $name' first"
        )
    }
    val files = mutableListOf<PlannedFile>()
    val repositoryBacked = readExisting(project.root, servicePath)?.contains("${type}Repository") == true
    files.add(buildServerTestFile(project, name, repositoryBacked))
    if (isKmpSharedClient(project)) {
        val clientPath = "${project.clientModule}/src/commonMain/kotlin/$base/client/sdk/${type}Client.kt"
        if (Files.isRegularFile(resolveSafe(project.root, clientPath))) {
            val offline = hasOfflineClientSupport(project) &&
                readExisting(project.root, clientPath)?.contains("OfflineWriteQueue") == true
            files.add(buildClientTestFile(project, name, offline = offline))
        }
    }
    return GenerationPlan(
        files = files,
        nextSteps = listOf("./build.sh test"),
        notes = listOf("Generated test stubs for feature '$name' without overwriting customized test files."),
    )
}

private fun isKmpSharedClient(project: KoTandemProject): Boolean {
    if (project.clientKind == ClientKind.KMP_SHARED) return true
    val clientModule = project.clientModule ?: return false
    return Files.isDirectory(resolveSafe(project.root, "$clientModule/src/commonMain/kotlin"))
}

private fun hasOfflineClientSupport(project: KoTandemProject): Boolean {
    if (project.offline) return true
    val clientModule = project.clientModule ?: return false
    val build = readExisting(project.root, "$clientModule/build.gradle.kts") ?: return false
    return "kotandem-offline" in build
}

private fun buildClientFiles(project: KoTandemProject, name: String, offline: Boolean): List<PlannedFile> {
    val clientModule = project.clientModule
        ?: throw CliRuntimeException("Client module is missing")
    val base = project.appPackage.replace('.', '/')
    val type = name.replaceFirstChar { it.uppercaseChar() }
    val values = mapOf("pkg" to project.appPackage, "Name" to type, "name" to name)
    val sdk = "$clientModule/src/commonMain/kotlin/$base/client/sdk"
    val clientPath = "$sdk/${type}Client.kt"
    val clientTemplate = if (offline) "FeatureClientOffline.kt" else "FeatureClient.kt"
    return buildList {
        if (offline) add(project.planTemplate("$sdk/OfflineReads.kt", "OfflineReads.kt", values))
        add(project.planTemplate(clientPath, clientTemplate, values))
        add(buildClientTestFile(project, name, offline))
    }
}

private fun buildClientTestFile(project: KoTandemProject, name: String, offline: Boolean): PlannedFile {
    val clientModule = project.clientModule
        ?: throw CliRuntimeException("Client module is missing")
    val base = project.appPackage.replace('.', '/')
    val type = name.replaceFirstChar { it.uppercaseChar() }
    val values = mapOf("pkg" to project.appPackage, "Name" to type, "name" to name)
    val testPath = "$clientModule/src/commonTest/kotlin/$base/client/sdk/${type}ClientTest.kt"
    val testTemplate = if (offline) "FeatureClientOfflineTest.kt" else "FeatureClientTest.kt"
    return project.planTemplate(testPath, testTemplate, values)
}

private fun buildServerTestFile(
    project: KoTandemProject,
    name: String,
    repositoryBacked: Boolean,
): PlannedFile {
    val serverModule = project.serverModule
    val base = project.appPackage.replace('.', '/')
    val type = name.replaceFirstChar { it.uppercaseChar() }
    val values = mapOf("pkg" to project.appPackage, "Name" to type, "name" to name)
    val testPath = "$serverModule/src/commonTest/kotlin/$base/$serverModule/service/${type}ServiceTest.kt"
    val testTemplate = if (repositoryBacked) "FeatureRepositoryServiceTest.kt" else "FeatureServiceTest.kt"
    return project.planTemplate(
        testPath, testTemplate, values,
        replaceTemplate = if (repositoryBacked) "FeatureServiceTest.kt" else null,
    )
}
