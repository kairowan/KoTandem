package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

private val wrapperFiles = listOf(
    "gradlew",
    "gradlew.bat",
    "gradle/wrapper/gradle-wrapper.jar",
    "gradle/wrapper/gradle-wrapper.properties",
    "gradle/libs.versions.toml",
    "tools/standards.gradle.kts",
)

/** 项目初始化计划中的单个目标文件与可执行位声明。 */
internal class ProjectFile(
    val relativePath: String,
    val bytes: ByteArray,
    val executable: Boolean = false,
)

/** 一次独立项目初始化的完整规划，不依赖文件系统写入，供 CLI、Web 与 IDE 插件共用。 */
internal class ProjectPlan(
    val spec: ProjectSpec,
    val files: List<ProjectFile>,
)

/** 解析预设默认值与显式命令行覆盖，并在写入任何文件前完成规格校验。 */
internal fun resolveProjectSpec(command: InitCommand): ProjectSpec {
    val name = command.target.fileName?.toString()
        ?: throw CliUsageException("Invalid destination")
    if (!name.matches(Regex("[a-z][a-z0-9-]{0,62}"))) throw CliUsageException("Invalid project name")
    val pkg = command.packageName ?: "io.kotandem.example.${name.replace("-", "")}"
    if (!validPackage(pkg)) throw CliUsageException("Invalid Kotlin package")
    val defaultClient = when (command.preset) {
        ProjectPreset.MINIMAL, ProjectPreset.BACKEND -> ClientKind.NATIVE_CLI
        ProjectPreset.KMP_MOBILE, ProjectPreset.FULLSTACK -> ClientKind.KMP_SHARED
    }
    val defaultDatabase = when (command.preset) {
        ProjectPreset.MINIMAL -> DatabaseKind.NONE
        ProjectPreset.BACKEND, ProjectPreset.KMP_MOBILE, ProjectPreset.FULLSTACK -> DatabaseKind.SQLITE
    }
    val mobilePreset = command.preset == ProjectPreset.KMP_MOBILE || command.preset == ProjectPreset.FULLSTACK
    val defaultMobileShell = mobilePreset && command.androidApp == null && command.iosApp == null
    val client = command.client ?: defaultClient
    val database = command.database ?: defaultDatabase
    val offline = command.offline ?: (mobilePreset && client == ClientKind.KMP_SHARED)
    val androidApp = command.androidApp ?: (defaultMobileShell && client == ClientKind.KMP_SHARED)
    val iosApp = command.iosApp ?: (defaultMobileShell && client == ClientKind.KMP_SHARED)
    if (offline && client != ClientKind.KMP_SHARED) {
        throw CliUsageException("--offline requires --client kmp-shared, --preset kmp-mobile or --preset fullstack")
    }
    if (androidApp && client != ClientKind.KMP_SHARED) {
        throw CliUsageException("--android-app requires --client kmp-shared, --preset kmp-mobile or --preset fullstack")
    }
    if (iosApp && client != ClientKind.KMP_SHARED) {
        throw CliUsageException("--ios-app requires --client kmp-shared, --preset kmp-mobile or --preset fullstack")
    }
    return ProjectSpec(
        name = name,
        packageName = pkg,
        preset = command.preset,
        client = client,
        database = database,
        offline = offline,
        androidApp = androidApp,
        iosApp = iosApp,
        sdkMode = command.sdkMode,
        sdkVersion = command.sdkVersion,
        mavenRepo = command.mavenRepo,
    )
}

/** 按项目规格生成完整文件清单；仅当提供 sdkHome 时读取 wrapper 与规范脚本字节。 */
internal fun planProject(spec: ProjectSpec, sdkHome: Path?): ProjectPlan {
    val entries = linkedMapOf<String, ProjectFile>()
    fun putText(path: String, text: String, executable: Boolean = false) {
        entries[path] = ProjectFile(path, text.toByteArray(Charsets.UTF_8), executable)
    }
    fun putTemplate(templateName: String, path: String = templateName, values: Map<String, String>, executable: Boolean = false) {
        putText(path, template(templateName, values), executable)
    }
    if (sdkHome != null) {
        for (file in wrapperFiles) {
            val source = sdkHome.resolve(file)
            val bytes = try {
                Files.readAllBytes(source)
            } catch (error: IOException) {
                throw CliRuntimeException("Missing SDK file $file: ${error.message ?: "I/O error"}")
            }
            entries[file] = ProjectFile(file, bytes, executable = file == "gradlew")
        }
    }
    val base = spec.packageName.replace('.', '/')
    val release = sdkHome?.resolve("kotandem-sdk.version")?.takeIf { spec.sdkMode == SdkMode.LOCAL && Files.isRegularFile(it) }
    val bundled = release != null
    if (release != null && (spec.sdkVersion != CLI_VERSION || Files.readString(release).trim() != CLI_VERSION)) {
        throw CliUsageException("Use the matching KoTandem SDK release for version ${spec.sdkVersion}")
    }
    val basicValues = mapOf(
        "pkg" to spec.packageName, "name" to spec.name, "port" to spec.serverPort.toString(), "sdkVersion" to spec.sdkVersion,
    )

    if (!spec.modularLayout) {
        putText("gradle.properties", renderGradleProperties())
        if (bundled) putText("settings.gradle.kts", renderSettings(spec, bundled))
        else putTemplate("settings.gradle.kts", values = basicValues)
        putTemplate("build.gradle.kts", values = basicValues)
        putTemplate("build.sh", values = basicValues, executable = true)
        putTemplate("README.md", values = basicValues)
        putTemplate("application.yaml", "config/application.yaml", values = basicValues)
        putTemplate("client.yaml", "config/client.yaml", values = basicValues)
        putTemplate("GreetingApi.kt", "contract/src/commonMain/kotlin/$base/contract/api/GreetingApi.kt", values = basicValues)
        putTemplate("contract.json", "contract/contract.json", values = basicValues)
        putTemplate("GreetingService.kt", "server/src/commonMain/kotlin/$base/server/service/GreetingService.kt", values = basicValues)
        putTemplate("server.kt", "server/src/nativeMain/kotlin/$base/server/bootstrap/Main.kt", values = basicValues)
        putTemplate("client.kt", "client/src/nativeMain/kotlin/$base/client/bootstrap/Main.kt", values = basicValues)
        if (sdkHome != null) putText(".kotandem-home", "$sdkHome\n")
        putText(".gitignore", defaultGitIgnore(includeDataDir = false))
        return ProjectPlan(spec, entries.values.toList())
    }

    putText("kotandem.yaml", renderProjectManifest(spec))
    putText("gradle.properties", renderGradleProperties() + if (spec.androidApp) "android.useAndroidX=true\n" else "")
    putText("settings.gradle.kts", renderSettings(spec, bundled))
    putText("build.gradle.kts", renderModularRootBuild(spec))
    putText("contract/build.gradle.kts", renderContractBuild(spec))
    putText("client/build.gradle.kts", renderClientBuild(spec))
    putText("server/build.gradle.kts", renderServerBuild(spec))
    putText("build.sh", renderModularBuildScript(spec), executable = true)
    putText("README.md", renderModularReadme(spec))
    putText("config/application.yaml", renderApplicationYaml(spec))
    if (spec.client == ClientKind.NATIVE_CLI) {
        putTemplate("client.yaml", "config/client.yaml", values = basicValues)
    }
    putTemplate("GreetingApi.kt", "contract/src/commonMain/kotlin/$base/contract/api/GreetingApi.kt", values = basicValues)
    putTemplate("contract.json", "contract/contract.json", values = basicValues)
    putTemplate("GreetingService.kt", "server/src/commonMain/kotlin/$base/server/service/GreetingService.kt", values = basicValues)

    when (spec.client) {
        ClientKind.NATIVE_CLI -> {
            putTemplate("client.kt", "client/src/nativeMain/kotlin/$base/client/bootstrap/Main.kt", values = basicValues)
        }
        ClientKind.KMP_SHARED -> {
            val clientTemplate = if (spec.offline) "GreetingClientOffline.kt" else "GreetingClient.kt"
            val testTemplate = if (spec.offline) "GreetingClientOfflineTest.kt" else "GreetingClientTest.kt"
            if (spec.offline) {
                putTemplate("OfflineReads.kt", "client/src/commonMain/kotlin/$base/client/sdk/OfflineReads.kt", basicValues)
            }
            putTemplate(clientTemplate, "client/src/commonMain/kotlin/$base/client/sdk/GreetingClient.kt", values = basicValues)
            putTemplate(testTemplate, "client/src/commonTest/kotlin/$base/client/sdk/GreetingClientTest.kt", values = basicValues)
        }
    }

    if (spec.database == DatabaseKind.NONE) {
        putTemplate("server.kt", "server/src/commonMain/kotlin/$base/server/bootstrap/Main.kt", values = basicValues)
    } else {
        putTemplate("server.db.kt", "server/src/commonMain/kotlin/$base/server/bootstrap/Main.kt", values = basicValues)
        val schema = if (spec.database == DatabaseKind.SQLITE) "main" else "kotandem"
        putTemplate(
            "GreetingRecord.kt",
            "server/src/commonMain/kotlin/$base/server/persistence/GreetingRecord.kt",
            values = mapOf("pkg" to spec.packageName, "schema" to schema),
        )
        val (sqlTemplate, commonBootstrapTemplate, jvmBootstrapTemplate, nativeBootstrapTemplate) = when (spec.database) {
            DatabaseKind.SQLITE -> listOf("InitSqlite.sql", "DatabaseBootstrapCommonSqlite.kt", "DatabaseBootstrapJvmSqlite.kt", "DatabaseBootstrapSqlite.kt")
            DatabaseKind.POSTGRES -> listOf("InitPostgres.sql", "DatabaseBootstrapCommonOptional.kt", "DatabaseBootstrapJvmPostgres.kt", "DatabaseBootstrapPostgres.kt")
            DatabaseKind.MYSQL -> listOf("InitMysql.sql", "DatabaseBootstrapCommonOptional.kt", "DatabaseBootstrapJvmMysql.kt", "DatabaseBootstrapMysql.kt")
            DatabaseKind.NONE -> error("Unreachable")
        }
        putTemplate(sqlTemplate, "server/sql/001_init.sql", values = basicValues)
        putTemplate(
            commonBootstrapTemplate,
            "server/src/commonMain/kotlin/$base/server/bootstrap/DatabaseBootstrap.kt",
            values = basicValues,
        )
        putTemplate(
            jvmBootstrapTemplate,
            "server/src/jvmMain/kotlin/$base/server/bootstrap/DatabaseBootstrap.kt",
            values = basicValues,
        )
        putTemplate(
            nativeBootstrapTemplate,
            "server/src/nativeMain/kotlin/$base/server/bootstrap/DatabaseBootstrap.kt",
            values = basicValues,
        )
    }

    if (spec.mobile) {
        putText("mobile/build.gradle.kts", renderMobileBuild(spec))
        val ui = "mobile/src/commonMain/kotlin/$base/mobile/ui"
        val app = if (spec.offline) "GreetingAppOffline.kt" else "GreetingApp.kt"
        putTemplate(app, "$ui/GreetingApp.kt", basicValues)
        putTemplate("GreetingScreen.kt", "$ui/GreetingScreen.kt", basicValues)
        putTemplate("GreetingState.kt", "$ui/GreetingState.kt", basicValues)
        putTemplate("GreetingStateTest.kt", "mobile/src/commonTest/kotlin/$base/mobile/ui/GreetingStateTest.kt", basicValues)
    }

    if (spec.androidApp) {
        putText("android/build.gradle.kts", renderAndroidAppBuild(spec))
        putTemplate("AndroidManifest.xml", "android/src/main/AndroidManifest.xml", basicValues)
        putTemplate("AndroidDebugManifest.xml", "android/src/debug/AndroidManifest.xml", basicValues)
        putTemplate("AndroidNetwork.xml", "android/src/debug/res/xml/local_network.xml", basicValues)
        putTemplate("run-android.sh", "android/run.sh", basicValues, executable = true)
        val android = "android/src/main/kotlin/$base/android"
        val activity = if (spec.offline) "AndroidMainActivityOffline.kt" else "AndroidMainActivity.kt"
        putTemplate(activity, "$android/app/MainActivity.kt", basicValues)
        if (spec.offline) {
            putTemplate("AndroidAppContainerOffline.kt", "$android/bootstrap/AppContainer.kt", basicValues)
            putTemplate("AndroidSyncWorker.kt", "$android/sync/GreetingSyncWorker.kt", basicValues)
            for (adapter in listOf("AndroidCredentialStore.kt", "RoomLocalStore.kt")) {
                putTemplate(adapter, "$android/store/$adapter", basicValues)
            }
        }
    }

    if (spec.iosApp) {
        val prefix = spec.appTypePrefix()
        val iosValues = basicValues + mapOf("AppPrefix" to prefix, "Framework" to "${prefix}UI")
        putTemplate("MainViewController.kt", "mobile/src/iosMain/kotlin/$base/mobile/bootstrap/MainViewController.kt", iosValues)
        putTemplate("IosApp.swift", "ios/Sources/${prefix}App.swift", iosValues)
        putTemplate("Info.plist", "ios/Info.plist", iosValues)
        putTemplate("App.xcconfig", "ios/App.xcconfig", iosValues)
        putTemplate("project.pbxproj", "ios/$prefix.xcodeproj/project.pbxproj", iosValues)
        putTemplate("App.xcscheme", "ios/$prefix.xcodeproj/xcshareddata/xcschemes/$prefix.xcscheme", iosValues)
        putTemplate("IosReadme.md", "ios/README.md", iosValues)
        putTemplate("run-ios.sh", "ios/run.sh", iosValues, executable = true)
    }

    if (spec.sdkMode == SdkMode.LOCAL && sdkHome != null) {
        putText(".kotandem-home", "$sdkHome\n")
    }
    putText(".gitignore", defaultGitIgnore(includeDataDir = spec.database == DatabaseKind.SQLITE))
    return ProjectPlan(spec, entries.values.toList())
}

private fun defaultGitIgnore(includeDataDir: Boolean): String = buildString {
    appendLine(".kotandem-home")
    appendLine(".gradle/")
    appendLine(".kotlin/")
    appendLine(".idea/")
    appendLine("local.properties")
    appendLine("xcuserdata/")
    appendLine("build/")
    appendLine(".env")
    appendLine("config/*-local.yaml")
    appendLine("config/*-local.yml")
    appendLine("config/*-local.json")
    if (includeDataDir) {
        appendLine("*.db")
        appendLine("*.db-wal")
        appendLine("*.db-shm")
    }
}

private fun renderGradleProperties(): String = buildString {
    appendLine("org.gradle.caching=true")
    appendLine("org.gradle.parallel=true")
    appendLine("org.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=768m -Dfile.encoding=UTF-8")
    appendLine("kotlin.mpp.enableCInteropCommonization=true")
}

private fun renderProjectManifest(spec: ProjectSpec): String = buildString {
    appendLine("kotandem:")
    appendLine("  formatVersion: 1")
    appendLine("  project: ${spec.name}")
    appendLine("  package: ${spec.packageName}")
    appendLine("  preset: ${spec.preset.cliValue}")
    appendLine("  layout: modular")
    appendLine("  sdk:")
    appendLine("    mode: ${spec.sdkMode.cliValue}")
    appendLine("    version: ${spec.sdkVersion}")
    appendLine("  client:")
    appendLine("    kind: ${spec.client.cliValue}")
    appendLine("    module: client")
    appendLine("    offline: ${spec.offline}")
    if (spec.client == ClientKind.KMP_SHARED) {
        appendLine("    xcframework: ${spec.frameworkBaseName()}")
    }
    appendLine("  server:")
    appendLine("    module: server")
    appendLine("    database: ${spec.database.cliValue}")
    appendLine("  contract:")
    appendLine("    module: contract")
    if (spec.mobile) {
        appendLine("  mobile:")
        appendLine("    android: ${spec.androidApp}")
        appendLine("    ios: ${spec.iosApp}")
    }
}

private fun StringBuilder.appendRepositories(spec: ProjectSpec, bundled: Boolean, plugins: Boolean) {
    appendLine("    repositories {")
    if (bundled) {
        appendLine("""        val sdk = providers.environmentVariable("KOTANDEM_HOME").orNull ?: file(".kotandem-home").readText().trim()""")
        appendLine("""        require(file("${'$'}sdk/kotandem-sdk.version").readText().trim() == "${spec.sdkVersion}") { "KoTandem SDK version mismatch" }""")
        appendLine("""        maven { url = uri(file("${'$'}sdk/repository")); content { includeGroup("io.kotandem") } }""")
    } else if (spec.sdkMode == SdkMode.MAVEN) {
        appendLine("        mavenLocal()")
        spec.mavenRepo?.let { appendLine("""        maven { url = uri("$it") }""") }
    }
    val filter = if (bundled) """ { content { excludeGroup("io.kotandem") } }""" else ""
    appendLine("        mavenCentral()$filter")
    if (plugins) appendLine("        gradlePluginPortal()$filter")
    if (spec.mobile) appendLine("        google()$filter")
    appendLine("    }")
}

private fun renderSettings(spec: ProjectSpec, bundled: Boolean): String = buildString {
    appendLine("pluginManagement {")
    if (bundled) {
        appendLine("""    plugins { id("io.kotandem") version "${spec.sdkVersion}" }""")
    } else if (spec.sdkMode == SdkMode.LOCAL) {
        appendLine("    val sdk = providers.environmentVariable(\"KOTANDEM_HOME\").orNull ?: file(\".kotandem-home\").readText().trim()")
        appendLine("    includeBuild(\"\$sdk/kotandem-gradle-plugin\")")
    } else if (!spec.central) {
        appendLine("    val localSdk = providers.environmentVariable(\"KOTANDEM_HOME\").orNull")
        appendLine("    if (localSdk != null) includeBuild(\"\$localSdk/kotandem-gradle-plugin\")")
    }
    appendRepositories(spec, bundled, plugins = true)
    appendLine("}")
    appendLine("dependencyResolutionManagement {")
    appendRepositories(spec, bundled, plugins = false)
    appendLine("}")
    if (spec.sdkMode == SdkMode.LOCAL && !bundled) {
        appendLine("includeBuild(providers.environmentVariable(\"KOTANDEM_HOME\").orNull ?: file(\".kotandem-home\").readText().trim())")
    }
    appendLine("rootProject.name = \"${spec.name}\"")
    appendLine("""val target = providers.gradleProperty("koTarget").orNull""")
    appendLine("""val ios = target in setOf("iosArm64", "iosSimulatorArm64")""")
    appendLine("""include("contract", "client")""")
    appendLine("""if (!ios && target != "js") include("server")""")
    if (spec.androidApp) {
        appendLine("""val android = providers.gradleProperty("koAndroid").orNull?.toBoolean()""")
        appendLine("""    ?: (target == null || providers.gradleProperty("koMobile").orNull == "android")""")
        appendLine("""if (android) include("android")""")
    }
    if (spec.mobile) {
        val mobileTargets = buildList {
            if (spec.androidApp) add("android")
            if (spec.iosApp) add("""ios || (target == null && System.getProperty("os.name") == "Mac OS X")""")
        }
        appendLine("""if (${mobileTargets.joinToString(" || ")}) include("mobile")""")
    }
}

private fun renderModularRootBuild(spec: ProjectSpec): String = buildString {
    if (spec.androidApp) {
        appendLine("buildscript {")
        appendLine("    if (findProject(\":mobile\") != null) {")
        appendLine("        repositories { google(); mavenCentral() }")
        appendLine("        dependencies {")
        appendLine("            classpath(libs.android.gradle)")
        if (spec.offline) appendLine("            if (findProject(\":android\") != null) classpath(libs.ksp.gradle)")
        appendLine("        }")
        appendLine("    }")
        appendLine("}")
        appendLine()
    }
    appendLine("plugins {")
    appendLine("    alias(libs.plugins.multiplatform) apply false")
    appendLine("    alias(libs.plugins.serialization) apply false")
    if (spec.mobile) appendLine("    alias(libs.plugins.compose.compiler) apply false")
    if (spec.central) {
        appendLine("    id(\"io.github.kairowan.kotandem\") version \"${spec.sdkVersion}\"")
    } else {
        appendLine("    id(\"io.kotandem\")")
    }
    appendLine("}")
    appendLine()
    appendLine("val sdkVersion = \"${spec.sdkVersion}\"")
    appendLine("extra[\"kotandemApplicationPackage\"] = \"${spec.packageName}\"")
    appendLine("extra[\"kotandemSdkVersion\"] = sdkVersion")
    appendLine("apply(from = \"tools/standards.gradle.kts\")")
    appendLine()
    appendLine("dependencies { add(\"kotandemGenerator\", \"${spec.group}:kotandem-codegen:\$sdkVersion\") }")
    appendLine()
    appendLine("kotandem {")
    appendLine("    application(")
    appendLine("        packageName = \"${spec.packageName}\",")
    appendLine("        contract = project(\":contract\"),")
    appendLine("        client = project(\":client\"),")
    appendLine("        server = findProject(\":server\"),")
    appendLine("    ) {")
    appendLine("        assembly {")
    appendLine("            bind(\"greeting\", \"${spec.packageName}.server.service.GreetingService\", \"${spec.packageName}.server.service.GreetingService\", \"prefix\")")
    appendLine("            bind(\"prefix\", \"kotlin.String\", \"${spec.packageName}.server.service.greetingPrefix\")")
    appendLine("        }")
    appendLine("    }")
    appendLine("}")
}

private fun dependencyNotation(spec: ProjectSpec, artifact: String): String =
    if (spec.sdkMode == SdkMode.MAVEN) "\"${spec.group}:$artifact\"" else "\"${spec.group}:$artifact:\$sdkVersion\""

private fun renderBomDependency(spec: ProjectSpec, scope: String): String =
    if (spec.sdkMode == SdkMode.MAVEN) "        $scope(project.dependencies.platform(\"${spec.group}:kotandem-bom:\$sdkVersion\"))\n" else ""

private fun StringBuilder.appendTargetSelection() {
    appendLine(
        """
        val sdkVersion = rootProject.extra["kotandemSdkVersion"] as String
        val selected = providers.gradleProperty("koTarget").orNull
        val host = when (System.getProperty("os.name")) {
            "Mac OS X" -> "macosArm64"
            "Linux" -> if (System.getProperty("os.arch") == "aarch64") "linuxArm64" else "linuxX64"
            else -> null
        }
        """.trimIndent()
    )
    appendLine()
}

private fun StringBuilder.appendSharedTargets() {
    appendLine(
        """
        |    if (selected == null || selected == "jvm") jvm()
        |    when (selected ?: host) {
        |        "macosArm64" -> macosArm64()
        |        "linuxX64" -> linuxX64()
        |        "linuxArm64" -> linuxArm64()
        |    }
        """.trimMargin()
    )
}

private fun renderContractBuild(spec: ProjectSpec): String = buildString {
    appendLine("plugins {")
    appendLine("    alias(libs.plugins.multiplatform)")
    appendLine("    alias(libs.plugins.serialization)")
    appendLine("}")
    appendLine()
    appendTargetSelection()
    appendLine("kotlin {")
    appendSharedTargets()
    if (spec.client == ClientKind.KMP_SHARED) {
        appendLine("    if (selected == \"iosArm64\" || (selected == null && host == \"macosArm64\")) iosArm64()")
        appendLine("    if (selected == \"iosSimulatorArm64\" || (selected == null && host == \"macosArm64\")) iosSimulatorArm64()")
    }
    appendLine("    sourceSets.commonMain.dependencies {")
    append(renderBomDependency(spec, "api"))
    appendLine("        api(${dependencyNotation(spec, "kotandem-contract")})")
    appendLine("    }")
    appendLine("}")
}

private fun renderClientBuild(spec: ProjectSpec): String = buildString {
    if (spec.client == ClientKind.KMP_SHARED) {
        appendLine("import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework")
        appendLine()
    }
    appendLine("plugins {")
    appendLine("    alias(libs.plugins.multiplatform)")
    appendLine("}")
    appendLine()
    appendTargetSelection()
    appendLine("kotlin {")
    if (spec.client == ClientKind.NATIVE_CLI) {
        appendLine("    if (selected == \"jvm\") {")
        appendLine("        jvm()")
        appendLine("    } else {")
        appendLine("        val target = when (selected ?: host) {")
        appendLine("            \"macosArm64\" -> macosArm64()")
        appendLine("            \"linuxX64\" -> linuxX64()")
        appendLine("            \"linuxArm64\" -> linuxArm64()")
        appendLine("            else -> error(\"Use ./build.sh or specify -PkoTarget\")")
        appendLine("        }")
        appendLine("        target.binaries.executable { entryPoint = \"${spec.packageName}.client.bootstrap.main\" }")
        appendLine("    }")
        appendLine("    sourceSets.commonMain.dependencies {")
        append(renderBomDependency(spec, "implementation"))
        appendLine("        implementation(project(\":contract\"))")
        appendLine("        implementation(${dependencyNotation(spec, "kotandem-client")})")
        appendLine("        implementation(${dependencyNotation(spec, "kotandem-config")})")
        appendLine("        implementation(libs.coroutines)")
        appendLine("    }")
    } else {
        val framework = spec.frameworkBaseName()
        appendSharedTargets()
        appendLine("    val iosTargets = buildList {")
        appendLine("        if (selected == \"iosArm64\" || (selected == null && host == \"macosArm64\")) add(iosArm64())")
        appendLine("        if (selected == \"iosSimulatorArm64\" || (selected == null && host == \"macosArm64\")) add(iosSimulatorArm64())")
        appendLine("    }")
        appendLine("    if (iosTargets.isNotEmpty()) {")
        appendLine("        val xcf = XCFramework(\"$framework\")")
        appendLine("        iosTargets.forEach { iosTarget ->")
        appendLine("            iosTarget.binaries.framework {")
        appendLine("                baseName = \"$framework\"")
        appendLine("                isStatic = true")
        appendLine("                xcf.add(this)")
        appendLine("            }")
        appendLine("        }")
        appendLine("    }")
        appendLine("    sourceSets.commonMain.dependencies {")
        append(renderBomDependency(spec, "api"))
        appendLine("        api(project(\":contract\"))")
        appendLine("        api(${dependencyNotation(spec, "kotandem-client")})")
        if (spec.offline) {
            appendLine("        api(${dependencyNotation(spec, "kotandem-offline")})")
        }
        appendLine("        implementation(libs.coroutines)")
        appendLine("    }")
        appendLine("    sourceSets.commonTest.dependencies {")
        appendLine("        implementation(kotlin(\"test\"))")
        appendLine("        implementation(libs.coroutines.test)")
        appendLine("    }")
    }
    appendLine("}")
}

private fun renderServerBuild(spec: ProjectSpec): String = buildString {
    if (spec.sdkMode == SdkMode.LOCAL) appendLine("import io.kotandem.gradle.plugin.generation.serverExecutable")
    appendLine("import org.gradle.api.tasks.JavaExec")
    appendLine()
    appendLine("plugins {")
    appendLine("    alias(libs.plugins.multiplatform)")
    appendLine("}")
    appendLine()
    appendTargetSelection()
    appendLine("kotlin {")
    appendLine("    if (selected == null || selected == \"jvm\") {")
    appendLine("        val jvmTarget = jvm()")
    appendLine("        val jvmCompilation = jvmTarget.compilations.getByName(\"main\")")
    appendLine("        val jvmClasspath = files(jvmCompilation.output.allOutputs, jvmCompilation.runtimeDependencyFiles)")
    appendLine("        val jvmDescriptor = layout.buildDirectory.file(\"kotandem/jvm-dev.txt\")")
    appendLine("        tasks.register(\"prepareJvmDev\") {")
    appendLine("            group = \"kotandem\"")
    appendLine("            description = \"Compile JVM classes and write the direct-launch descriptor for fast dev restarts.\"")
    appendLine("            dependsOn(\"jvmMainClasses\")")
    appendLine("            inputs.files(jvmClasspath)")
    appendLine("            outputs.file(jvmDescriptor)")
    appendLine("            doLast {")
    appendLine("                val out = jvmDescriptor.get().asFile")
    appendLine("                out.parentFile.mkdirs()")
    appendLine("                out.writeText(\"${spec.packageName}.server.bootstrap.MainKt\\n\${jvmClasspath.asPath}\\n\")")
    appendLine("            }")
    appendLine("        }")
    appendLine("        tasks.register<JavaExec>(\"runJvm\") {")
    appendLine("            group = \"kotandem\"")
    appendLine("            description = \"Run the KoTandem server on JVM for fast local development without Native linking.\"")
    appendLine("            classpath = jvmClasspath")
    appendLine("            mainClass.set(\"${spec.packageName}.server.bootstrap.MainKt\")")
    appendLine("            workingDir = rootProject.projectDir")
    appendLine("            standardInput = System.`in`")
    appendLine("        }")
    appendLine("    }")
    appendLine("    if (selected != \"jvm\" && (selected != null || host != null)) {")
    appendLine("        val target = when (selected ?: host) {")
    appendLine("            \"macosArm64\" -> macosArm64()")
    appendLine("            \"linuxX64\" -> linuxX64()")
    appendLine("            \"linuxArm64\" -> linuxArm64()")
    appendLine("            else -> error(\"Use ./build.sh or specify -PkoTarget\")")
    appendLine("        }")
    if (spec.sdkMode == SdkMode.LOCAL) {
        appendLine("""        project.serverExecutable(target, "${spec.packageName}.server.bootstrap", sdkVersion, libs.ktor.server, postgres = ${spec.database == DatabaseKind.POSTGRES})""")
    } else {
        appendLine("        target.binaries.executable { entryPoint = \"${spec.packageName}.server.bootstrap.main\" }")
    }
    appendLine("    }")
    appendLine("    sourceSets.commonMain.dependencies {")
    append(renderBomDependency(spec, "implementation"))
    appendLine("        implementation(project(\":contract\"))")
    appendLine("        implementation(${dependencyNotation(spec, "kotandem-server")})")
    if (spec.database != DatabaseKind.NONE) {
        appendLine("        implementation(${dependencyNotation(spec, "kotandem-data")})")
    }
    appendLine("        implementation(libs.coroutines)")
    appendLine("    }")
    appendLine("    sourceSets.commonTest.dependencies {")
    appendLine("        implementation(kotlin(\"test\"))")
    appendLine("        implementation(libs.coroutines.test)")
    appendLine("    }")
    val driverArtifact = when (spec.database) {
        DatabaseKind.SQLITE -> "kotandem-data-sqlite"
        DatabaseKind.POSTGRES -> "kotandem-data-postgres"
        DatabaseKind.MYSQL -> "kotandem-data-mysql"
        DatabaseKind.NONE -> null
    }
    if (driverArtifact != null) {
        appendLine("    sourceSets.matching { it.name == \"nativeMain\" }.configureEach {")
        appendLine("        dependencies {")
        appendLine("            implementation(${dependencyNotation(spec, driverArtifact)})")
        appendLine("        }")
        appendLine("    }")
    }
    appendLine("}")
}

private fun renderModularBuildScript(spec: ProjectSpec): String = buildString {
    appendLine("#!/usr/bin/env sh")
    appendLine("set -eu")
    appendLine("cd \"\$(dirname \"\$0\")\"")
    appendLine("case \"\$(uname -s):\$(uname -m)\" in")
    appendLine("    Darwin:arm64)")
    appendLine("        target=macosArm64")
    appendLine("        suffix=MacosArm64")
    appendLine("        if [ -z \"\${DEVELOPER_DIR:-}\" ] && [ \"\$(xcode-select -p)\" = /Library/Developer/CommandLineTools ] &&")
    appendLine("            [ -d /Applications/Xcode.app/Contents/Developer ]; then")
    appendLine("            export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer")
    appendLine("        fi ;;")
    appendLine("    Linux:x86_64) target=linuxX64; suffix=LinuxX64 ;;")
    appendLine("    Linux:aarch64) target=linuxArm64; suffix=LinuxArm64 ;;")
    appendLine("    *) echo \"Unsupported host\" >&2; exit 2 ;;")
    appendLine("esac")
    if (spec.client == ClientKind.NATIVE_CLI) {
        appendLine("mode=\${1:-all}")
        appendLine("case \"\$mode\" in")
        appendLine("    all)")
        appendLine("        ./gradlew --configuration-cache --console=plain \"-PkoTarget=\$target\" checkContractCompatibility linkDebugExecutable")
        appendLine("        echo \"server/build/bin/\$target/debugExecutable/server.kexe\"")
        appendLine("        echo \"client/build/bin/\$target/debugExecutable/client.kexe\"")
        appendLine("        ;;")
        appendLine("    fast)")
        appendLine("        ./gradlew --configuration-cache --console=plain -PkoTarget=jvm checkContractCompatibility :server:jvmTest")
        appendLine("        ;;")
        appendLine("    run)")
        appendLine("        ./gradlew --configuration-cache --console=plain -PkoTarget=jvm :server:runJvm")
        appendLine("        ;;")
        appendLine("    sync-contract)")
        appendLine("        ./gradlew --configuration-cache --console=plain -PkoTarget=jvm syncContractBaseline")
        appendLine("        ;;")
        appendLine("    *)")
        appendLine("        echo \"Usage: ./build.sh [all|fast|run|sync-contract]\" >&2")
        appendLine("        exit 2")
        appendLine("        ;;")
        appendLine("esac")
    } else {
        val framework = spec.frameworkBaseName()
        appendLine("mode=\${1:-all}")
        appendLine("case \"\$mode\" in")
        appendLine("    all)")
        appendLine("        ./gradlew --configuration-cache --console=plain \"-PkoTarget=\$target\" checkContractCompatibility \":server:linkDebugExecutable\$suffix\" \":client:compileKotlin\$suffix\"")
        appendLine("        ./gradlew --configuration-cache --console=plain -PkoTarget=jvm :client:jvmTest")
        appendLine("        echo \"server/build/bin/\$target/debugExecutable/server.kexe\"")
        appendLine("        ;;")
        appendLine("    fast)")
        appendLine("        ./gradlew --configuration-cache --console=plain -PkoTarget=jvm checkContractCompatibility :server:jvmTest :client:jvmTest")
        appendLine("        ;;")
        appendLine("    run)")
        appendLine("        ./gradlew --configuration-cache --console=plain -PkoTarget=jvm :server:runJvm")
        appendLine("        ;;")
        appendLine("    sync-contract)")
        appendLine("        ./gradlew --configuration-cache --console=plain -PkoTarget=jvm syncContractBaseline")
        appendLine("        ;;")
        appendLine("    test)")
        appendLine("        ./gradlew --configuration-cache --console=plain -PkoTarget=jvm :server:jvmTest :client:jvmTest")
        appendLine("        ;;")
        if (spec.iosApp) {
            appendLine("    ios|run-ios) exec ./ios/run.sh \"\$mode\" ;;")
        } else {
            appendLine("    ios)")
            appendLine("        ./gradlew --configuration-cache --console=plain -PkoTarget=iosSimulatorArm64 :client:compileKotlinIosSimulatorArm64")
            appendLine("        ;;")
        }
        appendLine("    xcframework)")
        appendLine("        ./gradlew --configuration-cache --console=plain :client:assemble${framework}XCFramework")
        appendLine("        echo \"client/build/XCFrameworks/release/$framework.xcframework\"")
        appendLine("        ;;")
        if (spec.androidApp) {
            appendLine("    android|run-android) exec ./android/run.sh \"\$mode\" ;;")
        }
        appendLine("    *)")
        val usage = "all|fast|run|sync-contract|test|ios|xcframework" +
            (if (spec.androidApp) "|android|run-android" else "") + (if (spec.iosApp) "|run-ios" else "")
        appendLine("        echo \"Usage: ./build.sh [$usage]\" >&2")
        appendLine("        exit 2")
        appendLine("        ;;")
        appendLine("esac")
    }
}

private fun renderApplicationYaml(spec: ProjectSpec): String = buildString {
    appendLine("kotandem:")
    appendLine("  application:")
    appendLine("    environment: development")
    appendLine("  server:")
    appendLine("    host: 127.0.0.1")
    appendLine("    port: ${spec.serverPort}")
    appendLine("    maxRequestBytes: 65536")
    appendLine("  auth:")
    appendLine("    token: \${KOTANDEM_TOKEN}")
    when (spec.database) {
        DatabaseKind.NONE -> Unit
        DatabaseKind.SQLITE -> {
            appendLine("  datasource:")
            appendLine("    default:")
            appendLine("      driver: sqlite")
            appendLine("      database: build/data/app.db")
        }
        DatabaseKind.POSTGRES -> {
            appendLine("  datasource:")
            appendLine("    default:")
            appendLine("      driver: postgresql")
            appendLine("      host: 127.0.0.1")
            appendLine("      port: 5432")
            appendLine("      database: kotandem")
            appendLine("      username: kotandem")
            appendLine("      password: \${KOTANDEM_PG_PASSWORD}")
        }
        DatabaseKind.MYSQL -> {
            appendLine("  datasource:")
            appendLine("    default:")
            appendLine("      driver: mysql")
            appendLine("      host: 127.0.0.1")
            appendLine("      port: 3306")
            appendLine("      database: kotandem")
            appendLine("      username: kotandem")
            appendLine("      password: \${KOTANDEM_PG_PASSWORD}")
        }
    }
}

private fun renderModularReadme(spec: ProjectSpec): String = buildString {
    appendLine("# ${spec.name}")
    appendLine()
    appendLine("- 预设：`${spec.preset.cliValue}`")
    appendLine("- 客户端形态：`${spec.client.cliValue}`${if (spec.offline) "（已启用 `kotandem-offline`）" else ""}")
    if (spec.mobile) {
        val shells = buildList {
            if (spec.androidApp) add("Android (`:android`)")
            if (spec.iosApp) add("Xcode (`ios/${spec.appTypePrefix()}.xcodeproj`)")
        }.joinToString(" + ")
        appendLine("- 移动端宿主：$shells")
    }
    appendLine("- 数据库适配器：`${spec.database.cliValue}`")
    if (spec.sdkMode == SdkMode.LOCAL) {
        appendLine("- Native 服务端默认使用 CIO。选用预编译运行库时，在 gradle.properties 指定 koRuntime、koRuntimeBundle 和 koRuntimeSha256，详见发布包 README.md 或源码仓库的 docs/guide/reference.md。")
    }
    appendLine("- SDK 消费模式：`${spec.sdkMode.cliValue}`（`${spec.sdkVersion}`）")
    appendLine()
    if (spec.mobile) {
        appendLine("## 第一次运行")
        appendLine()
        appendLine("使用 JDK 17 或更高版本。下列命令均在包含 `settings.gradle.kts` 和 `gradlew` 的工程根目录运行。")
        if (spec.sdkMode == SdkMode.LOCAL) {
            appendLine("本地 SDK 路径保存在 `.kotandem-home`。换机器后请设置 `KOTANDEM_HOME` 或重新创建此文件。")
        }
        appendLine()
        appendLine("### 启动本地后端")
        appendLine()
        appendLine("在第一终端生成临时演示令牌，复制到应用输入框。不要把令牌写入源码、构建配置或日志。")
        appendLine()
        appendLine("```sh")
        appendLine("export KOTANDEM_TOKEN=\"\$(openssl rand -hex 16)\"")
        appendLine("printf '%s' \"\$KOTANDEM_TOKEN\" | pbcopy  # macOS 复制到剪贴板，Linux 可改用 wl-copy")
        appendLine("./build.sh run")
        appendLine("```")
        appendLine()
        appendLine("保持该终端运行。第二终端可用 `curl http://127.0.0.1:${spec.serverPort}/healthz` 检查服务。")
        if (spec.androidApp) {
            appendLine()
            appendLine("### 运行 Android")
            appendLine()
            appendLine("1. 在 Android Studio 选择 **File → Open**，打开本工程根目录（不是 `android/`）。安装 SDK Platform 37 和 Platform-Tools，等待 Gradle Sync。")
            appendLine("2. 在 **Device Manager** 启动模拟器，第二终端执行 `./build.sh run-android`。脚本自动转发端口、构建、安装并启动。多设备用 `ANDROID_SERIAL` 指定。")
            appendLine("3. 用 IDE 运行时，先执行 `adb reverse tcp:${spec.serverPort} tcp:${spec.serverPort}`，再选择 `android` 应用和设备，点击 **Run**。设备重连后重新转发。")
        }
        if (spec.iosApp) {
            appendLine()
            appendLine("### 运行 iOS")
            appendLine()
            appendLine("在 Apple Silicon Mac 上安装完整 Xcode 和 iPhone 模拟器，在第二终端执行 `./build.sh run-ios`。也可直接打开 [${spec.appTypePrefix()}.xcodeproj](ios/${spec.appTypePrefix()}.xcodeproj)，选择 iPhone 模拟器并按 **⌘R**。详见 [iOS 说明](ios/README.md)。")
        }
        appendLine()
        appendLine("### 验证调用")
        appendLine()
        val greetings = buildList {
            if (spec.androidApp) add("`Hello, Android!`")
            if (spec.iosApp) add("`Hello, iOS!`")
        }
        appendLine("在应用里粘贴同一个令牌，点击 **Call backend**，应看到 ${greetings.joinToString(" 或 ")}。")
        if (spec.offline) {
            appendLine("首次调用成功后可用 **Read cached greeting** 读取缓存。")
            if (spec.iosApp) appendLine("iOS 示例使用内存缓存，退出应用后清空。")
            if (spec.androidApp) appendLine("Android 使用 Room。仅在选择后台刷新时，应用才会加密保存令牌并调度 WorkManager。")
        }
        appendLine()
        val ui = "mobile/src/commonMain/kotlin/${spec.packageName.replace('.', '/')}/mobile/ui"
        appendLine("### 修改共享页面")
        appendLine()
        appendLine("- [GreetingApp.kt]($ui/GreetingApp.kt) 连接客户端并管理页面生命周期。")
        appendLine("- [GreetingScreen.kt]($ui/GreetingScreen.kt) 定义页面布局和输入框。")
        appendLine("- [GreetingState.kt]($ui/GreetingState.kt) 校验令牌、处理重复点击和错误提示。")
        appendLine()
    }
    appendLine("## 构建与测试")
    appendLine()
    if (spec.client == ClientKind.KMP_SHARED) {
        appendLine("```sh")
        appendLine("./build.sh fast          # 契约检查与服务端、客户端 JVM 测试")
        appendLine("./build.sh sync-contract # 同步契约清单到 contract/contract.json")
        appendLine("./build.sh               # 构建原生服务端、检查契约并运行客户端 JVM 测试")
        appendLine("./build.sh test          # 运行服务端与客户端 JVM 测试")
        if (spec.androidApp) {
            appendLine("./build.sh android       # 构建 Android 调试 APK")
            appendLine("./gradlew :mobile:testAndroidHostTest  # 在开发机上运行共享页面状态测试")
        }
        if (spec.iosApp) {
            appendLine("./build.sh ios           # 构建 iOS 模拟器应用")
        } else {
            appendLine("./build.sh ios           # 编译 iOS 模拟器客户端库")
        }
        appendLine("./build.sh xcframework   # 单独导出客户端 SDK ${spec.frameworkBaseName()}.xcframework")
        appendLine("```")
        appendLine()
        appendLine("## 生成功能与测试")
        appendLine()
        appendLine("在工程根目录执行 `kotandem generate feature product --full`，再用 `./build.sh fast` 运行客户端与服务端测试。")
        appendLine("重复执行会复用内容一致的文件和迁移编号。手动编辑过的文件如有冲突，CLI 会在写入前停止。")
        appendLine()
        appendLine("客户端通过 `ProductClient.getProduct(id)` 读取。默认内存仓储初始为空，未写入的编号会返回 `NOT_FOUND`。")
        appendLine("写入与删除示例见 `ProductServiceTest.kt`，仅在服务端调用。接入数据库需要先审核和执行迁移，再注入 `GeneratedProductRepository(database)`。")
        if (spec.offline) {
            appendLine("离线读取请为每个账户使用独立的账户标识。`cachedProduct` 默认只在暂时性故障时回退缓存，鉴权失败会直接抛出。")
        }
    } else {
        appendLine("运行 `./build.sh` 构建原生服务端与命令行客户端可执行文件，启动前通过环境变量 `KOTANDEM_TOKEN` 提供演示令牌。")
    }
    if (spec.database != DatabaseKind.NONE) {
        appendLine()
        appendLine("## 内置插件与全栈扩展")
        appendLine()
        appendLine("- 服务端默认安装 `HealthPlugin`（开箱提供匿名 `GET /healthz`）与 `LiveSyncPlugin`（`LiveSyncHubKey`，配合数据库 `afterCommitValue` 实现事务提交后实时推送）。")
        appendLine("- 接入外部 SDK / 第三方服务可执行 `kotandem generate plugin <name>` 一键生成基于 `externalServicePlugin` 的标准插件与单测。")
        appendLine()
        appendLine("## 数据库与迁移")
        appendLine()
        appendLine("- 实体与仓储位于 `server/src/commonMain/kotlin/${spec.packageName.replace('.', '/')}/server/persistence/GreetingRecord.kt`。")
        appendLine("- 初始迁移脚本位于 `server/sql/001_init.sql`，可通过 `kotandem migration status` / `kotandem migration preview` 离线检查。")
        appendLine("- 驱动连接与显式迁移辅助位于 `server/src/commonMain/kotlin/${spec.packageName.replace('.', '/')}/server/bootstrap/DatabaseBootstrap.kt`（JVM 开发态经 `jvmMain` 通过 JDBC 桥接，Native 生产态经 `nativeMain` 直连原生驱动）。")
    }
    if (spec.sdkMode == SdkMode.MAVEN) {
        appendLine()
        appendLine("## Maven/BOM 依赖模式")
        appendLine()
        appendLine("本工程通过 `${spec.group}:kotandem-bom:${spec.sdkVersion}` 管理运行时依赖。")
        if (!spec.central) appendLine("私有仓库模式可设置 `KOTANDEM_HOME` 指向 SDK 目录以从本地加载插件。")
    }
}
