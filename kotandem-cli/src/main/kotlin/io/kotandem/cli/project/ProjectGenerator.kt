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
    val defaultOffline = command.preset == ProjectPreset.KMP_MOBILE || command.preset == ProjectPreset.FULLSTACK
    val defaultMobileShell = command.preset == ProjectPreset.FULLSTACK
    val client = command.client ?: defaultClient
    val database = command.database ?: defaultDatabase
    val offline = command.offline ?: (defaultOffline && client == ClientKind.KMP_SHARED)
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
    val basicValues = mapOf("pkg" to spec.packageName, "name" to spec.name)

    if (!spec.modularLayout) {
        putText("gradle.properties", renderGradleProperties())
        putTemplate("settings.gradle.kts", values = basicValues)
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
    putText("gradle.properties", renderGradleProperties())
    putText("settings.gradle.kts", renderModularSettings(spec))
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

    if (spec.androidApp) {
        putText("android/build.gradle.kts", renderAndroidAppBuild(spec))
        putTemplate("AndroidManifest.xml", "android/src/main/AndroidManifest.xml", values = basicValues)
        val containerTemplate = if (spec.offline) "AndroidAppContainerOffline.kt" else "AndroidAppContainer.kt"
        val activityTemplate = if (spec.offline) "AndroidMainActivityOffline.kt" else "AndroidMainActivity.kt"
        putTemplate(
            containerTemplate,
            "android/src/main/kotlin/$base/android/bootstrap/AppContainer.kt",
            values = basicValues,
        )
        putTemplate(
            activityTemplate,
            "android/src/main/kotlin/$base/android/app/MainActivity.kt",
            values = basicValues,
        )
        if (spec.offline) {
            putTemplate(
                "AndroidSyncWorker.kt",
                "android/src/main/kotlin/$base/android/sync/GreetingSyncWorker.kt",
                values = basicValues,
            )
        }
    }

    if (spec.iosApp) {
        val iosValues = mapOf(
            "name" to spec.name,
            "AppPrefix" to spec.appTypePrefix(),
            "Framework" to spec.frameworkBaseName(),
        )
        putTemplate("IosApp.swift", "ios/Sources/${spec.appTypePrefix()}App.swift", values = iosValues)
        putTemplate("IosViewModel.swift", "ios/Sources/GreetingViewModel.swift", values = iosValues)
        putTemplate("IosContentView.swift", "ios/Sources/ContentView.swift", values = iosValues)
        putTemplate("IosReadme.md", "ios/README.md", values = iosValues)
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
    if (spec.androidApp || spec.iosApp) {
        appendLine("  mobile:")
        appendLine("    android: ${spec.androidApp}")
        appendLine("    ios: ${spec.iosApp}")
    }
}

private fun renderModularSettings(spec: ProjectSpec): String = buildString {
    appendLine("pluginManagement {")
    if (spec.sdkMode == SdkMode.LOCAL) {
        appendLine("    val sdk = providers.environmentVariable(\"KOTANDEM_HOME\").orNull ?: file(\".kotandem-home\").readText().trim()")
        appendLine("    includeBuild(\"\$sdk/kotandem-gradle-plugin\")")
    } else {
        appendLine("    val localSdk = providers.environmentVariable(\"KOTANDEM_HOME\").orNull")
        appendLine("    if (localSdk != null) includeBuild(\"\$localSdk/kotandem-gradle-plugin\")")
    }
    appendLine("    repositories {")
    if (spec.sdkMode == SdkMode.MAVEN) {
        appendLine("        mavenLocal()")
        spec.mavenRepo?.let { appendLine("        maven { url = uri(\"$it\") }") }
    }
    appendLine("        mavenCentral()")
    appendLine("        gradlePluginPortal()")
    if (spec.androidApp) {
        appendLine("        if (providers.gradleProperty(\"koAndroid\").orNull == \"true\") google()")
    }
    appendLine("    }")
    appendLine("}")
    appendLine("dependencyResolutionManagement {")
    appendLine("    repositories {")
    if (spec.sdkMode == SdkMode.MAVEN) {
        appendLine("        mavenLocal()")
        spec.mavenRepo?.let { appendLine("        maven { url = uri(\"$it\") }") }
    }
    appendLine("        mavenCentral()")
    if (spec.androidApp) {
        appendLine("        if (providers.gradleProperty(\"koAndroid\").orNull == \"true\") google()")
    }
    appendLine("    }")
    appendLine("}")
    if (spec.sdkMode == SdkMode.LOCAL) {
        appendLine("includeBuild(providers.environmentVariable(\"KOTANDEM_HOME\").orNull ?: file(\".kotandem-home\").readText().trim())")
    }
    appendLine("rootProject.name = \"${spec.name}\"")
    appendLine("val clientOnly = providers.gradleProperty(\"koTarget\").orNull in setOf(\"iosArm64\", \"iosSimulatorArm64\", \"js\")")
    appendLine("include(\"contract\", \"client\")")
    appendLine("if (!clientOnly) include(\"server\")")
    if (spec.androidApp) {
        appendLine("if (providers.gradleProperty(\"koAndroid\").orNull == \"true\") include(\"android\")")
    }
}

private fun renderModularRootBuild(spec: ProjectSpec): String = buildString {
    if (spec.androidApp) {
        appendLine("buildscript {")
        appendLine("    if (providers.gradleProperty(\"koAndroid\").orNull == \"true\") {")
        appendLine("        repositories {")
        appendLine("            google()")
        appendLine("            mavenCentral()")
        appendLine("        }")
        appendLine("        dependencies {")
        appendLine("            classpath(\"com.android.tools.build:gradle:9.2.1\")")
        appendLine("        }")
        appendLine("    }")
        appendLine("}")
        appendLine()
    }
    appendLine("plugins {")
    appendLine("    alias(libs.plugins.multiplatform) apply false")
    appendLine("    alias(libs.plugins.serialization) apply false")
    appendLine("    id(\"io.kotandem\")")
    appendLine("}")
    appendLine()
    appendLine("extra[\"kotandemApplicationPackage\"] = \"${spec.packageName}\"")
    appendLine("extra[\"kotandemSdkVersion\"] = \"${spec.sdkVersion}\"")
    appendLine("apply(from = \"tools/standards.gradle.kts\")")
    appendLine()
    appendLine("val sdkVersion = \"${spec.sdkVersion}\"")
    appendLine("dependencies { add(\"kotandemGenerator\", \"io.kotandem:kotandem-codegen:\$sdkVersion\") }")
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
    if (spec.sdkMode == SdkMode.MAVEN) "\"io.kotandem:$artifact\"" else "\"io.kotandem:$artifact:\$sdkVersion\""

private fun renderBomDependency(spec: ProjectSpec, indent: String): String =
    if (spec.sdkMode == SdkMode.MAVEN) "${indent}implementation(project.dependencies.platform(\"io.kotandem:kotandem-bom:\$sdkVersion\"))\n" else ""

private fun renderContractBuild(spec: ProjectSpec): String = buildString {
    appendLine("plugins {")
    appendLine("    alias(libs.plugins.multiplatform)")
    appendLine("    alias(libs.plugins.serialization)")
    appendLine("}")
    appendLine()
    appendLine("val sdkVersion = rootProject.extra[\"kotandemSdkVersion\"] as String")
    appendLine("val selected = providers.gradleProperty(\"koTarget\").orNull")
    appendLine("val host = when (System.getProperty(\"os.name\")) {")
    appendLine("    \"Mac OS X\" -> \"macosArm64\"")
    appendLine("    \"Linux\" -> if (System.getProperty(\"os.arch\") == \"aarch64\") \"linuxArm64\" else \"linuxX64\"")
    appendLine("    else -> null")
    appendLine("}")
    appendLine()
    appendLine("kotlin {")
    appendLine("    if (selected == null || selected == \"jvm\") jvm()")
    appendLine("    if (selected == \"macosArm64\" || (selected == null && host == \"macosArm64\")) macosArm64()")
    appendLine("    if (selected == \"linuxX64\" || (selected == null && host == \"linuxX64\")) linuxX64()")
    appendLine("    if (selected == \"linuxArm64\" || (selected == null && host == \"linuxArm64\")) linuxArm64()")
    if (spec.client == ClientKind.KMP_SHARED) {
        appendLine("    if (selected == \"iosArm64\" || (selected == null && host == \"macosArm64\")) iosArm64()")
        appendLine("    if (selected == \"iosSimulatorArm64\" || (selected == null && host == \"macosArm64\")) iosSimulatorArm64()")
    }
    appendLine("    sourceSets.commonMain.dependencies {")
    append(renderBomDependency(spec, "        "))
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
    appendLine("val sdkVersion = rootProject.extra[\"kotandemSdkVersion\"] as String")
    appendLine("val selected = providers.gradleProperty(\"koTarget\").orNull")
    appendLine("val host = when (System.getProperty(\"os.name\")) {")
    appendLine("    \"Mac OS X\" -> \"macosArm64\"")
    appendLine("    \"Linux\" -> if (System.getProperty(\"os.arch\") == \"aarch64\") \"linuxArm64\" else \"linuxX64\"")
    appendLine("    else -> null")
    appendLine("}")
    appendLine()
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
        append(renderBomDependency(spec, "        "))
        appendLine("        implementation(project(\":contract\"))")
        appendLine("        implementation(${dependencyNotation(spec, "kotandem-client")})")
        appendLine("        implementation(${dependencyNotation(spec, "kotandem-config")})")
        appendLine("        implementation(libs.coroutines)")
        appendLine("    }")
    } else {
        val framework = spec.frameworkBaseName()
        appendLine("    if (selected == null || selected == \"jvm\") jvm()")
        appendLine("    if (selected == \"macosArm64\" || (selected == null && host == \"macosArm64\")) macosArm64()")
        appendLine("    if (selected == \"linuxX64\" || (selected == null && host == \"linuxX64\")) linuxX64()")
        appendLine("    if (selected == \"linuxArm64\" || (selected == null && host == \"linuxArm64\")) linuxArm64()")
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
        append(renderBomDependency(spec, "        "))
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
    appendLine("import org.gradle.api.tasks.JavaExec")
    appendLine()
    appendLine("plugins {")
    appendLine("    alias(libs.plugins.multiplatform)")
    appendLine("}")
    appendLine()
    appendLine("val sdkVersion = rootProject.extra[\"kotandemSdkVersion\"] as String")
    appendLine("val selected = providers.gradleProperty(\"koTarget\").orNull")
    appendLine("val host = when (System.getProperty(\"os.name\")) {")
    appendLine("    \"Mac OS X\" -> \"macosArm64\"")
    appendLine("    \"Linux\" -> if (System.getProperty(\"os.arch\") == \"aarch64\") \"linuxArm64\" else \"linuxX64\"")
    appendLine("    else -> null")
    appendLine("}")
    appendLine()
    appendLine("kotlin {")
    appendLine("    if (selected == \"jvm\") {")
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
    appendLine("    } else {")
    appendLine("        val target = when (selected ?: host) {")
    appendLine("            \"macosArm64\" -> macosArm64()")
    appendLine("            \"linuxX64\" -> linuxX64()")
    appendLine("            \"linuxArm64\" -> linuxArm64()")
    appendLine("            else -> error(\"Use ./build.sh or specify -PkoTarget\")")
    appendLine("        }")
    appendLine("        target.binaries.executable { entryPoint = \"${spec.packageName}.server.bootstrap.main\" }")
    appendLine("    }")
    appendLine("    sourceSets.commonMain.dependencies {")
    append(renderBomDependency(spec, "        "))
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

private fun renderAndroidAppBuild(spec: ProjectSpec): String = buildString {
    appendLine("plugins {")
    appendLine("    id(\"com.android.application\")")
    appendLine("}")
    appendLine()
    appendLine("val sdkVersion = rootProject.extra[\"kotandemSdkVersion\"] as String")
    appendLine()
    appendLine("android {")
    appendLine("    namespace = \"${spec.packageName}.android\"")
    appendLine("    compileSdk = 37")
    appendLine("    defaultConfig {")
    appendLine("        applicationId = \"${spec.packageName}.android\"")
    appendLine("        minSdk = 23")
    appendLine("        targetSdk = 36")
    appendLine("        versionCode = 1")
    appendLine("        versionName = \"0.1.0\"")
    appendLine("    }")
    appendLine("}")
    appendLine()
    appendLine("dependencies {")
    append(renderBomDependency(spec, "    "))
    appendLine("    implementation(project(\":client\"))")
    appendLine("    implementation(libs.coroutines)")
    if (spec.offline) {
        appendLine("    implementation(${dependencyNotation(spec, "kotandem-offline-room")})")
        appendLine("    implementation(\"androidx.work:work-runtime:2.11.2\")")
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
        appendLine("    ios)")
        appendLine("        ./gradlew --configuration-cache --console=plain -PkoTarget=iosSimulatorArm64 :client:compileKotlinIosSimulatorArm64")
        appendLine("        ;;")
        appendLine("    xcframework)")
        appendLine("        ./gradlew --configuration-cache --console=plain :client:assemble${framework}XCFramework")
        appendLine("        echo \"client/build/XCFrameworks/release/$framework.xcframework\"")
        appendLine("        ;;")
        if (spec.androidApp) {
            appendLine("    android)")
            appendLine("        ./gradlew --configuration-cache --console=plain -PkoTarget=jvm -PkoAndroid=true :android:assembleDebug")
            appendLine("        echo \"android/build/outputs/apk/debug/android-debug.apk\"")
            appendLine("        ;;")
        }
        appendLine("    *)")
        val usage = if (spec.androidApp) "all|fast|run|sync-contract|test|ios|xcframework|android" else "all|fast|run|sync-contract|test|ios|xcframework"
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
    appendLine("    port: 8080")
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
    if (spec.androidApp || spec.iosApp) {
        val shells = buildList {
            if (spec.androidApp) add("Android (`:android`)")
            if (spec.iosApp) add("iOS SwiftUI (`ios/`)")
        }.joinToString(" + ")
        appendLine("- 移动端宿主：$shells")
    }
    appendLine("- 数据库适配器：`${spec.database.cliValue}`")
    appendLine("- SDK 消费模式：`${spec.sdkMode.cliValue}`（`${spec.sdkVersion}`）")
    appendLine()
    appendLine("## 构建与运行")
    appendLine()
    if (spec.client == ClientKind.KMP_SHARED) {
        appendLine("默认运行 `./build.sh` 会构建原生服务端可执行文件、检查契约兼容性，并在 JVM 上运行 KMP 客户端共享测试。")
        appendLine()
        appendLine("```sh")
        appendLine("./build.sh run           # 开发态秒级启动本地 JVM 后端（免原生链接，支持 curl 与移动端联调）")
        appendLine("./build.sh fast          # 极速 JVM 循环：契约检查 + 服务端/客户端单测（不链接原生二进制）")
        appendLine("./build.sh sync-contract # 同步最新生成的契约清单到 contract/contract.json")
        appendLine("./build.sh               # 构建原生服务端 + 契约检查 + 客户端 JVM 测试")
        appendLine("./build.sh test          # 运行服务端与 KMP 共享客户端 JVM 测试")
        appendLine("./build.sh ios           # 在 macOS 上编译 iOS Simulator 目标")
        appendLine("./build.sh xcframework   # 在 macOS 上导出 ${spec.frameworkBaseName()}.xcframework")
        if (spec.androidApp) {
            appendLine("./build.sh android       # 构建 Android 调试 APK（需配置 Android SDK）")
        }
        appendLine("```")
        appendLine()
        if (spec.androidApp) {
            appendLine("Android 宿主模块位于 `android/`（已接入 `:client`${if (spec.offline) "、Room 离线存储、Keystore 与 WorkManager" else ""}），模拟器默认连接 `http://10.0.2.2:8080`。")
        } else {
            appendLine("Android 工程可通过 `:client` 的 JVM 构件接入。")
        }
        if (spec.iosApp) {
            appendLine("iOS SwiftUI 壳源码位于 `ios/Sources/`，执行 `./build.sh xcframework` 后按 `ios/README.md` 接入 Xcode。")
        } else {
            appendLine("iOS Xcode 工程可直接引入导出的 XCFramework。")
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
        appendLine("本工程通过 `io.kotandem:kotandem-bom:${spec.sdkVersion}` 管理运行时依赖。若 `io.kotandem` Gradle 插件尚未发布到配置的 Maven 仓库，构建前可设置 `KOTANDEM_HOME` 指向 SDK 目录以从本地加载插件。")
    }
}
