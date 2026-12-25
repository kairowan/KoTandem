package io.kotandem.cli.project

import java.nio.file.Files

/** 规划最小纵向功能切片，并在写入前检查模块结构、冲突和全部接线锚点。 */
internal fun planFeature(project: KoTandemProject, name: String, http: Boolean = false): GenerationPlan {
    val contractModule = project.contractModule
    val clientModule = project.clientModule
    if (contractModule != "contract" || clientModule != "client") {
        throw CliRuntimeException("Feature generation requires contract and client modules with the standard template layout")
    }
    val serverModule = project.serverModule
    val base = project.appPackage.replace('.', '/')
    val type = name.replaceFirstChar { it.uppercaseChar() }
    requireSourceDirectory(project.root, "$contractModule/src/commonMain/kotlin/$base/contract/api")
    requireSourceDirectory(project.root, "$clientModule/src")
    requireSourceDirectory(project.root, "$serverModule/src/commonMain/kotlin/$base/$serverModule/service")
    val apiPath = "$contractModule/src/commonMain/kotlin/$base/contract/api/${type}Api.kt"
    val dtoPath = "$contractModule/src/commonMain/kotlin/$base/contract/dto/${type}Dto.kt"
    val servicePath = "$serverModule/src/commonMain/kotlin/$base/$serverModule/service/${type}Service.kt"
    val apiTemplate = if (http) "FeatureHttpApi.kt" else "FeatureApi.kt"
    val api = template(apiTemplate, mapOf("pkg" to project.appPackage, "Name" to type, "name" to name))
    val dto = template("FeatureDto.kt", mapOf("pkg" to project.appPackage, "Name" to type, "name" to name))
    val service = template(
        "FeatureService.kt",
        mapOf("pkg" to project.appPackage, "Name" to type, "name" to name),
    )
    for ((path, content) in listOf(apiPath to api, dtoPath to dto, servicePath to service)) {
        val existing = readExisting(project.root, path)
        if (existing != null && existing != content) {
            throw CliRuntimeException("Refusing to overwrite existing file: $path")
        }
    }
    val buildRelative = "build.gradle.kts"
    val buildOriginal = readExisting(project.root, buildRelative)
        ?: throw CliRuntimeException("Missing build.gradle.kts")
    var build = buildOriginal
    val apiFqcn = "${project.appPackage}.contract.api.${type}Api"
    val serverExpr = if ("findProject(\":$serverModule\")" in build) {
        "findProject(\":$serverModule\")"
    } else {
        "project(\":$serverModule\")"
    }
    val usesAutoDiscovery = Regex("\\bapplication\\s*\\(").containsMatchIn(build)
    if (!usesAutoDiscovery && !Regex("\\bapi\\s*=\\s*\"${Regex.escape(apiFqcn)}\"").containsMatchIn(build)) {
        val proxy = singleQuotedValue(build, "proxyPackage") ?: "${project.appPackage}.client.proxy"
        val binding = singleQuotedValue(build, "bindingPackage")
            ?: "${project.appPackage}.$serverModule.routing"
        if (!validPackage(proxy) || !validPackage(binding)) {
            throw CliRuntimeException("Existing RPC proxy or binding package is invalid")
        }
        val snippet = listOf(
            "rpc(",
            "    api = \"$apiFqcn\",",
            "    contract = project(\":$contractModule\"),",
            "    client = project(\":$clientModule\"),",
            "    server = $serverExpr,",
            "    proxyPackage = \"$proxy\",",
            "    bindingPackage = \"$binding\",",
            ")",
        ).joinToString("\n")
        val bounds = kotandemBlock(build)
        build = appendToBlock(build, bounds.second, snippet)
    }
    val bindingPackage = singleQuotedValue(build, "bindingPackage")
        ?: "${project.appPackage}.$serverModule.routing"
    if (!validPackage(bindingPackage)) throw CliRuntimeException("Existing RPC binding package is invalid")
    val serviceType = "${project.appPackage}.$serverModule.service.${type}Service"
    val assembly = assemblyBlock(build, serverModule)
        ?: throw CliRuntimeException(
            "Feature generation needs a kotandem assembly(project(\":$serverModule\"), ...) block to bind $serviceType"
        )
    val assemblyText = build.substring(assembly.first, assembly.second + 1)
    val bindExisting = Regex("\\bbind\\s*\\(\\s*\"${Regex.escape(name)}\"\\s*,").containsMatchIn(assemblyText)
    if (bindExisting) {
        if ("\"$serviceType\"" !in assemblyText) {
            throw CliRuntimeException("Assembly module name '$name' is already bound to a different type")
        }
    } else {
        val snippet = "bind(\"$name\", \"$serviceType\", \"$serviceType\")"
        build = appendToBlock(build, assembly.second, snippet)
    }
    val mainPath = findServerMain(project)
    val mainOriginal = readExisting(project.root, mainPath) ?: throw CliRuntimeException("Missing server entry file: $mainPath")
    val routeFqcn = "$bindingPackage.bind${type}Api"
    var main = addImport(mainOriginal, routeFqcn)
    if (!Regex("\\bbind${Regex.escape(type)}Api\\s*\\{").containsMatchIn(main)) {
        val candidates = Regex(
            "(?m)^([ \\t]*)bind[A-Za-z0-9_]+Api[ \\t]*\\{[^\\n]*services\\[[A-Za-z0-9_]+Key\\][^\\n]*\\}[ \\t]*$"
        ).findAll(main).toList()
        val anchor = candidates.lastOrNull()
            ?: throw CliRuntimeException(
                "Cannot find an existing bindXApi { services[xKey] } line in $mainPath; wire $routeFqcn manually"
            )
        val indent = anchor.groupValues[1]
        val end = anchor.range.last + 1
        main = main.substring(0, end) + "\n" + indent + "bind${type}Api { services[${name}Key] }" + main.substring(end)
    }
    val files = mutableListOf(
        PlannedFile(apiPath, api),
        PlannedFile(dtoPath, dto),
        PlannedFile(servicePath, service),
    )
    if (build != buildOriginal) files.add(PlannedFile(buildRelative, build, buildOriginal))
    if (main != mainOriginal) files.add(PlannedFile(mainPath, main, mainOriginal))
    val suffix = serverModule.replaceFirstChar { it.uppercaseChar() }
    val tasks = "generate${type}Api generate${suffix}Assembly"
    val next = mutableListOf("./build.sh")
    hostTargetOrNull()?.let { next.add("./gradlew -PkoTarget=$it $tasks") }
    return GenerationPlan(
        files = files,
        nextSteps = next,
        notes = listOf(
            "Added RPC registration for $apiFqcn, assembly module '$name', and the server route in $mainPath.",
            "The service stub echoes the validated id. Replace it with real data access and authorization before use.",
        ),
    )
}

private fun requireSourceDirectory(root: java.nio.file.Path, relative: String) {
    val path = resolveSafe(root, relative)
    if (!Files.isDirectory(path)) {
        throw CliRuntimeException("Project does not have the expected KoTandem source directory: $relative")
    }
}

private fun singleQuotedValue(text: String, key: String): String? {
    val values = Regex("\\b${Regex.escape(key)}\\s*=\\s*\"([^\"]+)\"").findAll(text)
        .map { it.groupValues[1] }.toSet()
    return values.singleOrNull()
}

private fun findServerMain(project: KoTandemProject): String {
    val base = project.appPackage.replace('.', '/')
    for (sourceSet in listOf("commonMain", "nativeMain")) {
        val expected = "${project.serverModule}/src/$sourceSet/kotlin/$base/${project.serverModule}/bootstrap/Main.kt"
        if (Files.isRegularFile(resolveSafe(project.root, expected))) return expected
    }
    val source = resolveSafe(project.root, "${project.serverModule}/src")
    if (!Files.isDirectory(source)) {
        throw CliRuntimeException("Missing server source directory: ${project.serverModule}/src")
    }
    val found = mutableListOf<String>()
    Files.walk(source).use { paths ->
        val iterator = paths.iterator()
        while (iterator.hasNext()) {
            val file = iterator.next()
            if (!Files.isRegularFile(file) || file.fileName.toString().substringAfterLast('.', "") != "kt") continue
            val text = try {
                Files.readString(file)
            } catch (_: Exception) {
                continue
            }
            if ("kotandemApplication(" in text && "services[" in text) {
                found.add(project.root.relativize(file).toString().replace('\\', '/'))
            }
        }
    }
    if (found.size != 1) {
        throw CliRuntimeException("Expected one server bootstrap entry with kotandemApplication(...) routes, found ${found.size}")
    }
    return found.single()
}
